package com.autoread

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// ==== REFACTOR 计划标记（分支 dlx_dev_dev，完整说明见根目录 REFACTOR_PLAN.md）====
// TODO(REF-6) download:42 的 HttpURLConnection 样板与 DialogueRunner 的 4 处重复（且超时只有 4s/5s）→ Http.kt
// TODO(REF-7) 140 行的 ShortArray chunks 拼接与 DialogueRunner:582/:619 重复 → ShortArray.concat()；
//   DialogueRunner 的三处「下载 mp3 → 临时文件 → decodeFileToPcm48k → 删文件」应收敛到本文件的 decodeUrl()
// ==== 标记结束 ====

/**
 * 按单词取发音并转换成虚拟麦需要的 48k / mono / PCM16。
 *
 * 音源：有道发音接口（真人发音，type=1 英音 / type=2 美音），本地按词缓存。
 */
object Pronouncer {
    private const val TAG = "AutoRead.Pronouncer"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121 Mobile Safari/537.36"

    @Volatile
    var accent: Int = 2 // 2 = 美音, 1 = 英音

    fun pcm(context: Context, word: String): ShortArray? {
        val key = word.lowercase().replace(Regex("[^a-z'’-]"), "_")
        val dir = File(context.filesDir, "audio").apply { mkdirs() }
        val pcmFile = File(dir, "$key-$accent.pcm")
        if (pcmFile.exists()) {
            return runCatching { readPcm(pcmFile) }.getOrNull()
        }
        val mp3 = File(dir, "$key-$accent.mp3")
        if (!mp3.exists() && !download(word, mp3)) return null
        val pcm = runCatching { decodeAndResample(mp3) }.getOrElse {
            Log.e(TAG, "decode failed for $word", it)
            return null
        }
        runCatching { pcmFile.writeBytes(toBytes(pcm)) }
        return pcm
    }

    private fun download(word: String, target: File): Boolean = runCatching {
        val url = URL("https://dict.youdao.com/dictvoice?audio=${java.net.URLEncoder.encode(word, "UTF-8")}&type=$accent")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 5000
            setRequestProperty("User-Agent", USER_AGENT)
        }
        conn.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
        conn.disconnect()
        target.length() > 1000
    }.getOrElse {
        Log.w(TAG, "download failed for $word: $it")
        false
    }

    private fun toBytes(pcm: ShortArray): ByteArray {
        val out = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            out[2 * i] = (pcm[i].toInt() and 0xFF).toByte()
            out[2 * i + 1] = (pcm[i].toInt() shr 8).toByte()
        }
        return out
    }

    private fun readPcm(file: File): ShortArray {
        val bytes = file.readBytes()
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            val lo = bytes[2 * i].toInt() and 0xFF
            val hi = bytes[2 * i + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort()
        }
        return out
    }

    /** 供情景对话的 TTS 复用：把 mp3 文件解码成 48k 单声道 PCM16。 */
    fun decodeFileToPcm48k(file: File): ShortArray = decodeAndResample(file)

    private fun decodeAndResample(mp3: File): ShortArray {
        val extractor = MediaExtractor()
        extractor.setDataSource(mp3.absolutePath)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = i
                format = f
                break
            }
        }
        require(trackIndex >= 0 && format != null) { "no audio track" }
        extractor.selectTrack(trackIndex)

        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val chunks = ArrayList<ShortArray>()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buffer = codec.getInputBuffer(inIndex)!!
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, 10_000)
            if (outIndex >= 0) {
                val buffer = codec.getOutputBuffer(outIndex)!!
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val samples = ShortArray(info.size / 2)
                buffer.asShortBuffer().get(samples)
                chunks.add(samples)
                codec.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
        codec.stop()
        codec.release()
        extractor.release()

        val total = chunks.sumOf { it.size }
        val joined = ShortArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, joined, pos, c.size)
            pos += c.size
        }
        return resampleToMono48k(joined, sampleRate, channels)
    }

    private fun resampleToMono48k(src: ShortArray, srcRate: Int, channels: Int): ShortArray {
        val frames = src.size / channels
        val mono = if (channels == 1) src else ShortArray(frames) { i ->
            var sum = 0
            for (c in 0 until channels) sum += src[i * channels + c].toInt()
            (sum / channels).toShort()
        }
        if (srcRate == 48000) return mono
        val outLen = (frames.toLong() * 48000 / srcRate).toInt()
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i.toDouble() * srcRate / 48000
            val i0 = srcPos.toInt().coerceIn(0, frames - 1)
            val i1 = (i0 + 1).coerceAtMost(frames - 1)
            val frac = srcPos - i0
            out[i] = (mono[i0] * (1 - frac) + mono[i1] * frac).toInt().toShort()
        }
        return out
    }
}
