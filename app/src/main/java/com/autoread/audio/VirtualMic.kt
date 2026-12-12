package com.autoread.audio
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
import com.autoread.core.ShellElevation
/**
 * 虚拟麦克风注入器：用 VirtuMic 的 core 引擎部署一条 48k/16bit/单声道 的注入轨，
 * 后台线程持续写 PCM（空闲时写静音），从而让系统里任何录音 App 都"听到"我们喂的数据。
 */
object VirtualMic {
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

    /**
     * 待播放的 PCM。写入方可能是业务线程（例如情景对话在按下麦克风后延迟注入），
     * 读取方是 [feedLoop]，必须 volatile，否则注入可能长时间不被看到。
     */
    @Volatile
    private var pending: ShortArray? = null

    @Volatile
    var isDeployed: Boolean = false
        private set

    @Volatile
    var isPlaying: Boolean = false
        private set

    /**
     * 引擎是否**真的**可用。
     *
     * 不能只看 [isDeployed]：那是上一次部署成功的静态标记。而注入轨依赖进程当前的
     * shell 身份（`adoptShellPermissionIdentity`），一旦 `Elevation.release()` 或
     * instrumentation 结束，身份就没了；此时旧 track 需要重建会被 audioserver 拒绝
     * （logcat: `audio attributes tags not allowed for uid ...`，伴随
     * `restoreTrack_l ... failed status -1`）。
     *
     * 进程常驻时这个状态会一直残留，导致 `ensureEngine` 跳过提权、永远建不起来。
     * 所以判活要落到 track 的真实状态和喂音线程是否还活着上。
     */
    fun isHealthy(): Boolean {
        if (!isDeployed) return false
        val t = track ?: return false
        val state = runCatching { t.state }.getOrDefault(0)
        if (state != AudioTrack.STATE_INITIALIZED) return false
        val f = feeder ?: return false
        if (!f.isAlive) return false

        // 1) 连续写失败：audioserver 明确拒绝（身份失效 / 会话被回收）
        if (writeFailStreak >= DEAD_STREAK) return false

        // 2) **播放头停滞**：这是「读着读着变成录现实声音」的真正判据。
        //
        // 学习通每次录音结束时会拆掉 remote submix 的 output，注入轨需要重新绑定；
        // 而重新绑定要再查一次 `addr=` tag 权限（shell 身份已随 release 撤走）→ 被拒。
        // 此时 t.write() 是**阻塞**的：喂音线程卡在里面，既不返回错误、也不抛异常，
        // 线程状态、track.state 全都正常，只有播放头不再前进。
        // 结果就是：注入端以为自己还在写，录音端听到的却是真实麦克风。
        //
        // **心跳由喂音线程在 writeFrame 里持续记录，这里只读时间戳**。
        // 不能在这里「和上次调用时的播放头比较」：那样停滞窗口是按**调用间隔**算的。
        // 单词跟读 3~6 秒调用一次，能及时发现问题；情景对话一轮 40 秒才调用一次，
        // 两次之间播放头只要动过一次就会被判健康 —— 即使轨道早就死了。
        val stalled = System.currentTimeMillis() - lastHeadAdvanceAt
        if (stalled < HEAD_STALL_MS) {
            stallLogged = false
            return true
        }
        // 只记一次，避免每个词刷屏
        if (!stallLogged) {
            stallLogged = true
            Log.e(
                TAG,
                "playback head stalled ${stalled}ms (last=${lastHeadPosition}, " +
                    "writeFailStreak=$writeFailStreak) → 判定注入轨已断，需要重新部署"
            )
        }
        return false
    }

    /** 播放头停滞的告警只打一次，重新部署后复位。 */
    @Volatile
    private var stallLogged = false

    /** 上次观察到的播放头位置。 */
    @Volatile
    private var lastHeadPosition: Int = -1

    /** 播放头上一次前进的时间戳。 */
    @Volatile
    private var lastHeadAdvanceAt: Long = 0L

    /**
     * 播放头停滞多久算失效。
     *
     * 太短会误伤：两次录音之间的间隙、以及 `t.write` 被消费完的瞬间，播放头会短暂停住。
     * 2 秒足够覆盖正常间隙，又能在一轮朗读（3 秒长按）之内发现问题。
     */
    private const val HEAD_STALL_MS = 2_000L

    private const val PREFS = "virtual_mic"
    private const val PREF_WIDE_SOURCES = "wide_sources"

    /**
     * 注入任务覆盖的录音源。
     *
     * 默认只有 [MediaRecorder.AudioSource.DEFAULT] / MIC / VOICE_COMMUNICATION ——
     * 这三类是目前流程实测走到的源；源越多，策略越容易和系统里其它录音方互相干扰
     * （早期一次挂 7 个源的版本并不稳）。
     *
     * 但学习通不同练习项可能换录音源（VOICE_RECOGNITION 等）。源不在任务列表里时
     * 策略不生效，录音会直接落到真实麦克风 —— 症状正是「注入了却录到环境声」。
     * 用 MIC_WIDE 广播可以验证这个假设：
     *
     *     adb shell am broadcast -n com.autoread/.service.RunReceiver \
     *       -a com.autoread.MIC_WIDE --ez on true
     *
     * 改完要重建轨道才生效（见 [setWideSources] 的日志提示）。
     */
    private fun sourcesOf(context: Context): IntArray {
        val base = intArrayOf(
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )
        val wide = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_WIDE_SOURCES, false)
        if (!wide) return base
        return base + intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.VOICE_PERFORMANCE
        )
    }

    /** 切换宽源模式（调试开关）。**不会**自动重建轨道：先 stop() 再 start() 才生效。 */
    fun setWideSources(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_WIDE_SOURCES, on).apply()
        Log.i(TAG, "wide sources=$on（需 stop + start 重建轨道后才生效）")
    }

    fun isWideSources(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_WIDE_SOURCES, false)

    /** 本次部署声明的录音源（诊断用，例如 `48k sources=DEFAULT,MIC,VOICE_COMMUNICATION`）。 */
    fun declaredSources(context: Context): String = sourcesOf(context).joinToString(",") { sourceName(it) }

    /**
     * 当前**正在录音的会话**用的 AudioSource。
     *
     * 这是「注入了却录到环境声」唯一可靠的判据：注入任务只对声明过的源生效，
     * 录音方一旦用了别的源（不同品牌的策略、不同练习项都可能换源），策略不命中，
     * 录音就直接落到真实麦克风 —— 而注入端一切正常（`isHealthy()=true`、播放头照走）。
     *
     * 需要 `MODIFY_AUDIO_ROUTING`，提权后本进程一直持有 shell 身份，能查。
     *
     * @return 形如 `VOICE_RECOGNITION(6)`；没有活动录音时是 `none`；被系统拒绝时说明原因。
     */
    fun activeRecordingSources(context: Context): String = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val configs = am.activeRecordingConfigurations
        if (configs.isNullOrEmpty()) {
            "none"
        } else {
            configs.joinToString(",") { "${sourceName(it.audioSource)}(${it.audioSource})" }
        }
    }.getOrElse { "查询失败:${it.javaClass.simpleName}" }

    /** AudioSource 常量名，日志里比数字好读。 */
    private fun sourceName(src: Int): String = when (src) {
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_UPLINK -> "VOICE_UPLINK"
        MediaRecorder.AudioSource.VOICE_DOWNLINK -> "VOICE_DOWNLINK"
        MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        MediaRecorder.AudioSource.VOICE_PERFORMANCE -> "VOICE_PERFORMANCE"
        else -> "SRC#$src"
    }

    fun start(context: Context): Result<Unit> = runCatching {
        // 注意：这里必须用 isHealthy() 而不是 isDeployed。残留的 isDeployed=true 配上
        // 已经失效的 track（身份没了、轨被拒）会让流程一直读不上分，症状是分数恒定为
        // 静音的 10 分左右，日志却说「虚拟麦克风已在运行」。
        if (isHealthy()) return@runCatching
        if (isDeployed) {
            Log.w(TAG, "deployed but unhealthy (track state/stale identity), redeploy")
            stop()
        }
        check(ShellElevation.isElevated) { "尚未提权，先执行 Shizuku 提权" }

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val sources = sourcesOf(context)
        Log.i(TAG, "mission sources=${sources.joinToString(", ") { sourceName(it) }}")
        val mission = AudioMission(format, sources)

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
        // 播放头判活的基线：刚部署时播放头还没被观察到，
        // 不先置好时间戳的话，isHealthy() 会立刻按「停滞 2 秒」误判为失效。
        writeFailStreak = 0
        lastHeadPosition = runCatching { t.playbackHeadPosition }.getOrDefault(-1)
        lastHeadAdvanceAt = System.currentTimeMillis()
        stallLogged = false
        feeder = Thread({ feedLoop(t) }, "mic-feeder").apply {
            isDaemon = true
            start()
        }
        // 部署时一般还没有活动录音（none）；这一行主要是确认这条查询通道本身可用
        // （需要 MODIFY_AUDIO_ROUTING，提权后本进程一直持有 shell 身份）。
        Log.i(TAG, "virtual mic deployed: $format；当前活动录音源=${activeRecordingSources(context)}")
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
                    if (!writeFrame(t, frame)) return
                    off += n
                }
                isPlaying = false
            } else {
                if (!writeFrame(t, silence)) return
            }
        }
    }

    /**
     * 写一帧 PCM。
     *
     * 以前直接调用 `t.write(...)` 忽略返回值：track 死后 write 一直返回负值，后台
     * 线程空转，而 `isDeployed` 仍是 true，流程继续「读到静音」，分数恒在 10 分上下。
     *
     * 但**不能一失败就判定轨道死亡**：录音方（学习通）结束录音时会关闭 remote submix，
     * 此时 write 会返回 -4（`ERROR_DEAD_OBJECT`），轨道在下一轮录音时其实还能用。
     * 实测时序：部署后正常喂音 8.8 秒，学习通停止录音那一刻才出现 -4。
     *
     * 所以这里区分处理：
     * - 单个会话里连续失败才认为轨道真死了（[DEAD_STREAK] 帧，约 1.2 秒）；
     * - 只是零星失败时保持 [isDeployed]，让下一轮录音继续用。
     */
    private fun writeFrame(t: AudioTrack, frame: ShortArray): Boolean {
        val n = runCatching { t.write(frame, 0, FRAME_SAMPLES) }.getOrDefault(-1)
        if (n >= 0) {
            if (writeFailStreak > 0) {
                Log.i(TAG, "track write recovered after $writeFailStreak failures")
            }
            writeFailStreak = 0
            // 心跳：喂音线程自己确认播放头有没有前进。判活只看这个时间戳，
            // 与外部调用 isHealthy() 的频率无关。
            val head = runCatching { t.playbackHeadPosition }.getOrDefault(-1)
            if (head >= 0 && head != lastHeadPosition) {
                lastHeadPosition = head
                lastHeadAdvanceAt = System.currentTimeMillis()
            }
            return true
        }
        writeFailStreak++
        if (writeFailStreak == 1) {
            Log.w(TAG, "track write failed first time (n=$n, t=${System.currentTimeMillis()})")
        }
        if (writeFailStreak < DEAD_STREAK) return true   // 偶发，先忍
        Log.e(
            TAG,
            "track write failed $writeFailStreak times in a row (last=$n): " +
                "marking mic as dead for redeploy"
        )
        isDeployed = false
        running = false
        return false
    }

    /** 连续写失败计数；成功一帧就清零。 */
    @Volatile
    private var writeFailStreak = 0

    /**
     * 一行诊断文本，排查「跑着跑着没声音」时打进日志。
     *
     * 关键字段：`headAgo` 是播放头上一次前进距今的毫秒数 —— 它是判活的唯一依据，
     * 一旦接近 [HEAD_STALL_MS] 就说明注入端已经写不进（或被写阻塞）了。
     */
    fun status(): String {
        val t = track
        val state = t?.let { runCatching { it.state }.getOrDefault(-1) } ?: -1
        val head = t?.let { runCatching { it.playbackHeadPosition }.getOrDefault(-1) } ?: -1
        val headAgo = if (lastHeadAdvanceAt <= 0) -1L else System.currentTimeMillis() - lastHeadAdvanceAt
        return "healthy=${isHealthy()} deployed=$isDeployed state=$state head=$head " +
            "headAgo=${headAgo}ms writeFail=$writeFailStreak playing=$isPlaying"
    }

    /** 连续失败多少帧判定轨道死亡（20ms/帧 → 60 帧 ≈ 1.2 秒）。 */
    private const val DEAD_STREAK = 60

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

        // 先停下 track，再等喂音线程退出。
        //
        // 顺序不能反：喂音线程可能正阻塞在 t.write() 里（track 失去 output 时 write 会卡住），
        // 直接 join 只能等超时，然后主线程去 release() 一个仍被写线程使用的 track，
        // 行为未定义 —— 表现就是下一次部署出来的轨道看着正常、实际不发声。
        // track.stop() 能让阻塞的 write 尽快返回。
        val t = track
        if (t != null) runCatching { t.stop() }
        runCatching { feeder?.join(1_000) }
        val f = feeder
        if (f != null && f.isAlive) {
            Log.w(TAG, "mic feeder still alive after stop, interrupting")
            runCatching { f.interrupt() }
            runCatching { f.join(300) }
        }

        runCatching { t?.release() }
        runCatching { handle?.close() }
        track = null
        handle = null
        feeder = null
        pending = null
        isDeployed = false
        isPlaying = false

        // 状态必须一起复位，否则残留的计数会让下一次刚部署就被判成"失效"
        writeFailStreak = 0
        lastHeadPosition = -1
        lastHeadAdvanceAt = 0L
        stallLogged = false
    }
}
