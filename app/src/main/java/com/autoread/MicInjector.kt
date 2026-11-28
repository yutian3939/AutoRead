package com.autoread

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import com.indidevs.virtumic.core.AudioMission
import com.indidevs.virtumic.core.VMicEngine
import com.indidevs.virtumic.core.VMicHandle
import kotlin.math.PI
import kotlin.math.sin

/**
 * 虚拟麦克风注入器：用 VirtuMic 的 core 引擎部署一条 48k/16bit/单声道 的注入轨，
 * 后台线程持续写 PCM（空闲时写静音），从而让系统里任何录音 App 都"听到"我们喂的数据。
 */
object MicInjector {
    private const val TAG = "AutoRead.Mic"
    const val SAMPLE_RATE = 48000
    private const val FRAME_SAMPLES = 960 // 20ms

    @Volatile
    private var handle: VMicHandle? = null

    @Volatile
    private var track: AudioTrack? = null

    @Volatile
    private var running = false

    private var feeder: Thread? = null

    @Volatile
    private var pending: ShortArray? = null

    @Volatile
    var isDeployed: Boolean = false
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    fun start(context: Context): Result<Unit> = runCatching {
        if (isDeployed) return@runCatching
        check(Elevation.isElevated) { "尚未提权，先执行 Shizuku 提权" }
        val routing = context.checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING")
        val capture = context.checkSelfPermission("android.permission.CAPTURE_AUDIO_OUTPUT")
        if (routing != android.content.pm.PackageManager.PERMISSION_GRANTED ||
            capture != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            error("提权未生效（MODIFY_AUDIO_ROUTING=$routing, CAPTURE_AUDIO_OUTPUT=$capture），请确认 Shizuku 正常")
        }

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val mission = AudioMission(
            format,
            intArrayOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.VOICE_PERFORMANCE
            )
        )

        val h = VMicEngine(context).deployMic(mission)
        val t = requireNotNull(h.createManualTrack()) { "createManualTrack returned null" }
        t.play()

        handle = h
        track = t
        running = true
        isDeployed = true
        feeder = Thread({ feedLoop(t) }, "mic-feeder").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "virtual mic deployed: $format")
    }

    private fun feedLoop(t: AudioTrack) {
        val silence = ShortArray(FRAME_SAMPLES)
        val frame = ShortArray(FRAME_SAMPLES)
        while (running) {
            val src = pending
            if (src != null) {
                pending = null
                isPlaying = true
                var off = 0
                while (off < src.size && running) {
                    val n = minOf(FRAME_SAMPLES, src.size - off)
                    System.arraycopy(src, off, frame, 0, n)
                    if (n < FRAME_SAMPLES) {
                        java.util.Arrays.fill(frame, n, FRAME_SAMPLES, 0.toShort())
                    }
                    t.write(frame, 0, FRAME_SAMPLES)
                    off += n
                }
                isPlaying = false
            } else {
                t.write(silence, 0, FRAME_SAMPLES)
            }
        }
    }

    /** 直接喂一段 PCM16 单声道 48k 数据。 */
    fun playPcm(pcm: ShortArray) {
        pending = pcm
    }

    /** 生成并播放一段正弦测试音。 */
    fun playTone(freq: Double = 440.0, seconds: Double = 2.0) {
        val total = (SAMPLE_RATE * seconds).toInt()
        val pcm = ShortArray(total)
        for (i in 0 until total) {
            pcm[i] = (sin(2 * PI * freq * i / SAMPLE_RATE) * 0.35 * Short.MAX_VALUE).toInt().toShort()
        }
        playPcm(pcm)
        Log.i(TAG, "tone queued: ${freq}Hz ${seconds}s")
    }

    fun stop() {
        running = false
        runCatching { feeder?.join(500) }
        runCatching { track?.stop() }
        runCatching { track?.release() }
        runCatching { handle?.close() }
        track = null
        handle = null
        isDeployed = false
    }
}
