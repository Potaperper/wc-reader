package com.potaperper.wereadtv.tts

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 免费 Edge TTS：通过微软 Edge 浏览器的在线朗读通道合成语音。
 * 非官方接口，无需 Key；可能因微软策略调整而失效。
 */
class EdgeTtsPlayer(
    private val ctx: Context,
    private val voice: String,
) {
    companion object {
        private const val TRUSTED_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val WSS_BASE =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
        private const val SEC_MS_GEC_VERSION = "2-143.0.3650.75"
        private val POISON = File("")

        /** 进程级单例 OkHttpClient，避免每次朗读/跨章泄漏线程池与连接池 */
        private val sharedHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }

    private val appContext = ctx.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val playerLock = Any()

    @Volatile
    private var stopFlag = false

    @Volatile
    private var activeWs: WebSocket? = null

    @Volatile
    private var activeQueue: LinkedBlockingQueue<Pair<File, String>>? = null

    private var producer: Thread? = null
    private var consumer: Thread? = null
    private var currentPlayer: MediaPlayer? = null

    fun speak(
        text: String,
        onStatus: (String) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
        onSentence: (String) -> Unit = {},
    ) {
        stop()
        stopFlag = false
        val chunks = chunk(text)
        if (chunks.isEmpty()) {
            onError("没有可朗读的文字")
            return
        }
        val baseDir = File(appContext.cacheDir, "edge_tts").apply { mkdirs() }
        // 清理上一次残留的旧会话目录
        baseDir.listFiles()?.forEach { old ->
            try { old.deleteRecursively() } catch (_: Exception) {}
        }
        val sessionDir = File(baseDir, "s_${System.nanoTime()}").apply { mkdirs() }
        val queue = LinkedBlockingQueue<Pair<File, String>>(3)
        activeQueue = queue
        val errorOnce = AtomicBoolean(false)
        fun fail(msg: String) {
            if (errorOnce.compareAndSet(false, true)) {
                stopFlag = true
                queue.clear()
                mainHandler.post { onError(msg) }
            }
        }

        onStatus("正在连接语音服务…")
        producer = Thread {
            try {
                for ((idx, chunk) in chunks.withIndex()) {
                    if (stopFlag) break
                    val file = File(sessionDir, "part_$idx.mp3")
                    val ok = synthesizeWithRetry(chunk, file)
                    if (!ok) {
                        if (!stopFlag) fail("语音服务连接失败，请检查网络后重试")
                        break
                    }
                    if (stopFlag) {
                        try { file.delete() } catch (_: Exception) {}
                        break
                    }
                    while (!stopFlag) {
                        if (queue.offer(file to chunk, 300, TimeUnit.MILLISECONDS)) break
                    }
                }
                if (!stopFlag) {
                    queue.offer(POISON to "", 2, TimeUnit.SECONDS)
                }
            } catch (_: InterruptedException) {
                // stopped
            } catch (e: Exception) {
                if (!stopFlag) fail("语音合成失败：${e.message}")
            }
        }.apply { name = "edge-tts-synth"; isDaemon = true; start() }

        consumer = Thread {
            var started = false
            try {
                while (!stopFlag) {
                    val item = queue.poll(300, TimeUnit.MILLISECONDS) ?: continue
                    val file = item.first
                    if (file === POISON) break
                    try {
                        if (stopFlag) break
                        if (!started) {
                            started = true
                            mainHandler.post { if (!stopFlag) onStatus("开始播放") }
                        }
                        mainHandler.post { if (!stopFlag) onSentence(item.second) }
                        playFile(file)
                    } finally {
                        try { file.delete() } catch (_: Exception) {}
                    }
                }
                if (!stopFlag) mainHandler.post { if (!stopFlag) onDone() }
            } catch (_: InterruptedException) {
                // stopped
            } catch (e: Exception) {
                if (!stopFlag) fail("语音播放失败：${e.message}")
            } finally {
                try { sessionDir.deleteRecursively() } catch (_: Exception) {}
            }
        }.apply { name = "edge-tts-play"; isDaemon = true; start() }
    }

    fun stop() {
        stopFlag = true
        try { activeWs?.cancel() } catch (_: Exception) {}
        activeWs = null
        activeQueue?.clear()
        activeQueue = null
        synchronized(playerLock) {
            val mp = currentPlayer
            currentPlayer = null
            if (mp != null) {
                try { mp.stop() } catch (_: Exception) {}
                try { mp.release() } catch (_: Exception) {}
            }
        }
        producer?.interrupt()
        consumer?.interrupt()
        producer = null
        consumer = null
    }

    private fun playFile(file: File) {
        if (stopFlag || !file.exists() || file.length() == 0L) return
        val mp = MediaPlayer()
        val latch = CountDownLatch(1)
        val registered = synchronized(playerLock) {
            if (stopFlag) {
                try { mp.release() } catch (_: Exception) {}
                false
            } else {
                currentPlayer = mp
                true
            }
        }
        if (!registered) return
        try {
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { latch.countDown() }
            mp.setOnErrorListener { _, _, _ ->
                latch.countDown()
                true
            }
            mp.prepare()
            synchronized(playerLock) {
                if (stopFlag || currentPlayer !== mp) return
                mp.start()
            }
            while (!latch.await(200, TimeUnit.MILLISECONDS)) {
                if (stopFlag) break
            }
        } finally {
            synchronized(playerLock) {
                if (currentPlayer === mp) {
                    currentPlayer = null
                    try { mp.stop() } catch (_: Exception) {}
                    try { mp.release() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun synthesizeWithRetry(text: String, out: File): Boolean {
        repeat(2) { attempt ->
            if (stopFlag) return false
            if (synthesize(text, out)) return true
            if (attempt == 0 && !stopFlag) {
                try {
                    Thread.sleep(400)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        return false
    }

    /** 单句合成：一个 WebSocket 请求，收集 MP3 字节写入文件 */
    private fun synthesize(text: String, out: File): Boolean {
        if (stopFlag) return false
        val connId = UUID.randomUUID().toString().replace("-", "")
        val token = EdgeTtsToken.generate(System.currentTimeMillis(), TRUSTED_TOKEN)
        val url = "$WSS_BASE?TrustedClientToken=$TRUSTED_TOKEN" +
            "&ConnectionId=$connId&Sec-MS-GEC=$token&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION"
        val request = Request.Builder()
            .url(url)
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36" +
                    " (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0",
            )
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Cookie", "muid=" + UUID.randomUUID().toString().replace("-", "").uppercase(Locale.US) + ";")
            .build()

        val done = CountDownLatch(1)
        val success = AtomicBoolean(false)
        val audio = ByteArrayOutputStream()
        val requestId = UUID.randomUUID().toString().replace("-", "")
        val date = httpDate()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (stopFlag) {
                    webSocket.cancel()
                    done.countDown()
                    return
                }
                val config = "X-Timestamp:$date\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":" +
                    "{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
                    "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}"
                webSocket.send(config)
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' " +
                    "xml:lang='zh-CN'><voice name='$voice'><prosody rate='+0%' pitch='+0Hz'>" +
                    escapeXml(text) + "</prosody></voice></speak>"
                val msg = "X-RequestId:$requestId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:$date\r\n" +
                    "Path:ssml\r\n\r\n" + ssml
                webSocket.send(msg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    val hasAudio = synchronized(audio) { audio.size() > 0 }
                    success.set(hasAudio)
                    done.countDown()
                    webSocket.close(1000, null)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                if (data.size < 2) return
                val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                if (data.size < 2 + headerLen) return
                val header = String(data, 2, headerLen, Charsets.UTF_8)
                if (header.contains("Path:audio")) {
                    synchronized(audio) {
                        audio.write(data, 2 + headerLen, data.size - 2 - headerLen)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                done.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                done.countDown()
            }
        }
        val ws = sharedHttp.newWebSocket(request, listener)
        activeWs = ws

        val timeoutTask = Runnable {
            try { ws.cancel() } catch (_: Exception) {}
            done.countDown()
        }
        mainHandler.postDelayed(timeoutTask, 20_000)
        return try {
            done.await(22, TimeUnit.SECONDS)
            mainHandler.removeCallbacks(timeoutTask)
            val bytes = synchronized(audio) {
                if (audio.size() > 0) audio.toByteArray() else null
            }
            if (stopFlag || !success.get() || bytes == null) {
                false
            } else {
                FileOutputStream(out).use { it.write(bytes) }
                true
            }
        } catch (_: Exception) {
            mainHandler.removeCallbacks(timeoutTask)
            false
        } finally {
            if (activeWs === ws) activeWs = null
            try { ws.cancel() } catch (_: Exception) {}
        }
    }

    private fun httpDate(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date())
    }

    private fun escapeXml(s: String): String = buildString(s.length + 16) {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }

    private fun chunk(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val maxLen = 260
            var end = minOf(start + maxLen, text.length)
            if (end < text.length) {
                val idx = intArrayOf(
                    text.lastIndexOf('。', end - 1),
                    text.lastIndexOf('！', end - 1),
                    text.lastIndexOf('？', end - 1),
                    text.lastIndexOf('\n', end - 1),
                    text.lastIndexOf('；', end - 1),
                ).max()
                if (idx > start + 20) end = idx + 1
            }
            val s = text.substring(start, end).trim()
            if (s.isNotEmpty()) out.add(s)
            start = end
        }
        return out
    }
}
