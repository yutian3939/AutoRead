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
    private const val INJECTION_RETRY_MS = 200L
    private const val INJECTION_TIMEOUT_MS = 8_000L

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
        // 关键：adoptShellPermissionIdentity 对 audioserver 的生效是异步的（Android 16 上实测
        // 需要数百毫秒~数秒）。建轨过早会被 audioserver 以“audio attributes tags not allowed”
        // 拒绝，得到的 AudioTrack 处于未初始化状态。因此这里轮询重试，而不是只试一次。
        val t = createInjectionTrack(h, INJECTION_TIMEOUT_MS)
        if (t == null) {
            // 失败时把已注册的 policy 关掉，避免残留策略影响下一次重试
            runCatching { h.close() }
            error("注入轨创建失败（等待 shell 身份生效超时）")
        }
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

    /**
     * 反复尝试创建注入轨，直到 AudioTrack 真正初始化（或超时）。
     *
     * Android 16 起 audioserver 会校验注入轨上的 `addr=` tag，而
     * `adoptShellPermissionIdentity` 的生效是异步的：提权后立刻建轨会被拒，
     * 返回一个未初始化的 AudioTrack。这里以 200ms 间隔重试，避免依赖固定 sleep。
     */
    private fun createInjectionTrack(h: VMicHandle, timeoutMs: Long): AudioTrack? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var attempt = 0
        var emptyTracks = 0
        while (true) {
            attempt++
            val track = runCatching { h.createManualTrack() }.getOrNull()
            if (track == null) {
                // 返回 null 说明客户端权限检查没过（policyReadyToUse=false），
                // 即 shell 身份没有真正作用到本进程。这种情况重试没用，交给上层重新提权。
                emptyTracks++
                if (emptyTracks >= 2) {
                    Log.e(TAG, "adopted identity not effective (policy not ready), give up early")
                    return null
                }
            }
            if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                Log.i(TAG, "injection track ready after $attempt attempt(s)")
                return track
            }
            runCatching { track?.release() }
            if (System.currentTimeMillis() >= deadline) {
                Log.e(TAG, "injection track still unavailable after $attempt attempt(s)")
                return null
            }
            Log.w(TAG, "injection track not ready (attempt $attempt), retry in ${INJECTION_RETRY_MS}ms")
            Thread.sleep(INJECTION_RETRY_MS)
        }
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
