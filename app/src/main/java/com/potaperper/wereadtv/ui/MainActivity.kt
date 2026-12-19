package com.potaperper.wereadtv.ui

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.potaperper.wereadtv.api.WeReadApi
import com.potaperper.wereadtv.model.Book
import com.potaperper.wereadtv.model.Chapter
import com.potaperper.wereadtv.model.ChapterContent
import com.potaperper.wereadtv.model.ReadProgress
import com.potaperper.wereadtv.update.UpdateInfo
import com.potaperper.wereadtv.update.UpdateManager
import com.potaperper.wereadtv.util.LocalProgress
import com.potaperper.wereadtv.util.Theme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主界面：扫码登录 → 书架 ⇄ 阅读器。
 * 遥控器：方向键翻页/移动焦点，OK 确认/呼出目录，MENU 字号，BACK 逐级返回。
 */
class MainActivity : Activity() {

    companion object {
        private val crashLoggerInstalled = AtomicBoolean(false)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val api by lazy { WeReadApi(this) }
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Cookie 定期续期：微信读书 skey 约 6 小时过期，每 30 分钟续一次 */
    private var renewalJob: Job? = null
    private var qrPollingJob: Job? = null
    private var openBookJob: Job? = null
    private var loadChapterJob: Job? = null

    /** 独立的 IO 作用域（进程级）：进度上报等短任务不随 Activity 销毁而取消 */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isUiAlive(): Boolean = !isFinishing && !isDestroyed

    private fun safeDismiss(dialog: Dialog?) {
        if (dialog == null) return
        try {
            if (dialog.isShowing) dialog.dismiss()
        } catch (_: Exception) {
        }
    }

    private fun startCookieRenewal() {
        renewalJob?.cancel()
        renewalJob = scope.launch {
            while (true) {
                delay(30 * 60 * 1000L)
                try {
                    withContext(Dispatchers.IO) { api.renewCookie() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("MainActivity", "后台续期失败: ${e.message}")
                }
            }
        }
    }

    private lateinit var root: FrameLayout
    private var shelfView: ShelfView? = null
    private var readerView: ReaderView? = null
    private var qrLoginView: QrLoginView? = null
    private var currentBook: Book? = null
    private var activeToastView: TextView? = null

    // ---------- 弹窗引用（退出/销毁时统一清理，防止 WindowLeaked / BadTokenException） ----------
    private var settingsDialog: Dialog? = null
    private var updateDialog: Dialog? = null
    private var readyDialog: Dialog? = null
    private var infoDialog: Dialog? = null

    // ---------- 字号 ----------

    var fontSizeSp: Float
        get() = Theme.fontPx(this)
        set(value) { Theme.setFontPx(this, value) }

    /** 1px 步进，14–40px */
    val fontSizeSteps: FloatArray = FloatArray(27) { 14f + it }

    /** 主界面（书架）也响应设置键 */
    private var shelfSettingsHandler: (() -> Unit)? = null

    fun openSettingsFromShelf() {
        shelfSettingsHandler?.invoke() ?: showThemePanel()
    }

    fun cycleFontSize() {
        val idx = fontSizeSteps.indexOfFirst { it == fontSizeSp }
        val next = if (idx < 0) 0 else (idx + 1) % fontSizeSteps.size
        fontSizeSp = fontSizeSteps[next]
        readerView?.applyZoom()
        showToast("字号 ${fontSizeSp.toInt()}")
    }

    /** 排版设置里按步进调字号（1px/步） */
    fun stepFontSize(delta: Int) {
        val exact = fontSizeSteps.indexOfFirst { it == fontSizeSp }
        val idx = if (exact >= 0) exact else fontSizeSteps.indexOfFirst { it > fontSizeSp }
            .let { if (it < 0) fontSizeSteps.size - 1 else it }
        fontSizeSp = fontSizeSteps[(idx + delta).coerceIn(0, fontSizeSteps.size - 1)]
        readerView?.applyZoom()
    }

    fun showThemePanel(initialTab: Int = ThemePanel.TAB_BG) {
        if (!isUiAlive() || settingsDialog != null) return
        readerView?.pauseAutoScrollForPanel()
        val panel = ThemePanel(this, initialTab, onChanged = { color ->
            shelfView?.setBackgroundColor(color)
            shelfView?.refreshTheme()
            readerView?.applyTheme()
        }, onDismiss = { closeSettings() })

        val dialog = Dialog(
            this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
        )
        dialog.setContentView(panel)
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnDismissListener {
            settingsDialog = null
            if (isUiAlive()) {
                if (readerView != null) readerView?.restoreFocus() else shelfView?.focusGrid()
            }
        }
        settingsDialog = dialog
        try {
            dialog.show()
        } catch (_: Exception) {
            settingsDialog = null
        }
    }

    private fun closeSettings() {
        val d = settingsDialog
        settingsDialog = null
        safeDismiss(d)
    }

    fun onLayoutPrefChanged() {
        readerView?.applyLayoutPrefs()
    }

    fun onTextColorChanged() {
        readerView?.applyTheme()
    }

    fun onCornerInfoChanged() {
        readerView?.refreshHudVisibility()
    }

    fun onFontChanged() {
        readerView?.applyFont()
    }

    fun onDarkModeChanged() {
        val bg = Theme.bgColor(this)
        shelfView?.setBackgroundColor(bg)
        shelfView?.refreshTheme()
        readerView?.applyTheme()
    }

    fun onReaderModeChanged() {
        readerView?.applyReaderMode()
    }

    fun onAutoScrollSpeedChanged() {
        readerView?.applyAutoScrollSpeed()
    }

    fun onTtsVoiceChanged() {
        readerView?.onTtsVoiceChanged()
    }

    fun onColumnsChanged() {
        readerView?.applyColumns()
    }

    fun onPdfModeChanged() {
        readerView?.applyReaderMode()
    }

    // ---------- 生命周期 ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        installCrashLogger()
        root = FrameLayout(this)
        setContentView(root)

        maybeAutoCheckUpdate()

        if (api.hasCookie) {
            showShelf()
            refreshShelf()
            startCookieRenewal()
        } else {
            startQrLogin()
        }
    }

    override fun onDestroy() {
        qrPolling = false
        qrPollingJob?.cancel()
        openBookJob?.cancel()
        loadChapterJob?.cancel()
        renewalJob?.cancel()
        scope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        safeDismiss(settingsDialog); settingsDialog = null
        safeDismiss(updateDialog); updateDialog = null
        safeDismiss(readyDialog); readyDialog = null
        safeDismiss(infoDialog); infoDialog = null
        readerView?.saveProgress(captureAsync = false)
        readerView?.release()
        readerView = null
        shelfView?.release()
        shelfView = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        val pending = pendingInstallApk
        if (pending != null && pending.exists() &&
            (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())
        ) {
            pendingInstallApk = null
            mainHandler.postDelayed({ if (isUiAlive()) installApk(pending) }, 400)
        }
    }

    override fun onPause() {
        super.onPause()
        readerView?.saveProgress(captureAsync = true)
    }

    // ---------- 视图切换 ----------

    private fun swapView(v: View) {
        activeToastView = null
        root.removeAllViews()
        root.addView(v, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    fun showShelf() {
        if (!isUiAlive()) return
        qrPolling = false
        qrPollingJob?.cancel()
        openBookJob?.cancel()
        loadChapterJob?.cancel()
        readerView?.saveProgress(captureAsync = false)
        readerView?.release()
        readerView = null
        currentBook = null
        val v = shelfView ?: ShelfView(this) { book -> openBook(book) }.also {
            shelfView = it
        }
        v.setBackgroundColor(Theme.bgColor(this))
        shelfSettingsHandler = { showThemePanel() }
        swapView(v)
        v.requestFocus()
    }

    fun startQrLogin() {
        if (!isUiAlive()) return
        openBookJob?.cancel()
        loadChapterJob?.cancel()
        readerView?.saveProgress(captureAsync = false)
        readerView?.release()
        readerView = null
        currentBook = null
        val v = QrLoginView(this) {
            qrPolling = false
            qrPollingJob?.cancel()
            if (api.hasCookie) {
                showShelf(); refreshShelf()
            } else {
                finish()
            }
        }
        qrLoginView = v
        swapView(v)
        beginQrPolling()
    }

    private var qrPolling = false

    @Volatile
    private var pendingOtp: String? = null

    fun submitOtp(otp: String) {
        pendingOtp = otp
    }

    private fun beginQrPolling() {
        qrPollingJob?.cancel()
        qrPolling = true
        qrPollingJob = scope.launch {
            try {
                val session = withContext(Dispatchers.IO) { api.beginQrLogin() }
                if (!qrPolling || !isUiAlive()) return@launch
                qrLoginView?.showQr(session.qrUrl)
                qrLoginView?.setStatus("请用微信扫描二维码")

                var otpShown = false
                var consecutiveWait = 0
                while (qrPolling && isUiAlive()) {
                    val otp = pendingOtp
                    pendingOtp = null
                    val result = try {
                        withContext(Dispatchers.IO) { api.pollQrLogin(session.uid, otp ?: "") }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (!qrPolling || !isUiAlive()) return@launch
                    when (result) {
                        null -> Unit
                        is WeReadApi.QrPollResult.NeedOtp -> {
                            if (!otpShown) {
                                otpShown = true
                                qrLoginView?.setStatus("请在手机微信确认，或输入页面提示的验证码")
                                qrLoginView?.showOtpInput()
                            }
                        }
                        is WeReadApi.QrPollResult.OtpMismatch -> {
                            otpShown = false
                            qrLoginView?.setStatus("验证码错误，请重新输入")
                            qrLoginView?.showOtpInput()
                        }
                        is WeReadApi.QrPollResult.Expired -> {
                            showToast("二维码已过期，正在刷新")
                            beginQrPolling()
                            return@launch
                        }
                        is WeReadApi.QrPollResult.Success -> {
                            qrPolling = false
                            showToast("登录成功")
                            showShelf()
                            refreshShelf()
                            startCookieRenewal()
                            return@launch
                        }
                        is WeReadApi.QrPollResult.Waiting -> {
                            consecutiveWait++
                            if (consecutiveWait % 15 == 0) {
                                qrLoginView?.setStatus("等待扫码中...")
                            }
                        }
                    }
                    delay(2000)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (qrPolling && isUiAlive()) qrLoginView?.setStatus("登录失败: ${e.message}")
            }
        }
    }

    // ---------- 书架 ----------

    fun refreshShelf(silent: Boolean = false) {
        scope.launch {
            try {
                val books = withContext(Dispatchers.IO) {
                    val arr = api.shelfSync()
                    val list = mutableListOf<Book>()
                    for (i in 0 until arr.length()) {
                        list.add(Book.fromJson(arr.getJSONObject(i)))
                    }
                    list.sortByDescending { it.readUpdateTime }
                    list
                }
                if (!isUiAlive()) return@launch
                shelfView?.setBooks(books)
                if (!silent) showToast("书架已刷新")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isUiAlive()) return@launch
                val isAuth = e is WeReadApi.AuthExpiredException ||
                    (e.message ?: "").contains("登录") || (e.message ?: "").contains("鉴权")
                if (isAuth) {
                    showToast("登录已过期，请重新扫码")
                    startQrLogin()
                } else {
                    shelfView?.showError(e.message ?: "未知错误")
                    if (!silent) showToast("刷新失败：${e.message}")
                }
            }
        }
    }

    fun refreshShelfFromUi() {
        showToast("正在刷新…")
        refreshShelf(silent = false)
    }

    // ---------- 阅读 ----------

    private fun openBook(book: Book) {
        if (!isUiAlive()) return
        qrPolling = false
        qrPollingJob?.cancel()
        openBookJob?.cancel()
        loadChapterJob?.cancel()
        // 防止双击书架封面泄漏旧 ReaderView
        readerView?.saveProgress(captureAsync = false)
        readerView?.release()
        readerView = null

        currentBook = book
        val reader = ReaderView(this, book) {
            showShelf()
        }
        readerView = reader
        swapView(reader)
        reader.requestFocus()

        openBookJob = scope.launch {
            try {
                val chapters = withContext(Dispatchers.IO) {
                    Chapter.fromArray(api.chapterInfos(book.bookId))
                }
                if (!isUiAlive() || readerView !== reader) return@launch
                if (chapters.isEmpty()) throw Exception("目录为空")
                reader.setChapters(chapters)
                val progress = withContext(Dispatchers.IO) {
                    runCatching { ReadProgress.fromJson(api.getProgress(book.bookId)) }
                        .getOrDefault(ReadProgress(book.bookId, -1, 0, 0))
                }
                if (!isUiAlive() || readerView !== reader) return@launch
                val local = LocalProgress.load(this@MainActivity, book.bookId)
                val localIdx = local?.let { p ->
                    chapters.indexOfFirst { it.chapterUid == p.chapterUid }
                } ?: -1
                val cloudIdx = chapters.indexOfFirst { it.chapterUid == progress.chapterUid }
                when {
                    local != null && localIdx >= 0 && (cloudIdx < 0 || localIdx >= cloudIdx) ->
                        reader.openAt(local.chapterUid, local.offset, local.percent)
                    progress.chapterUid > 0 ->
                        reader.openAt(progress.chapterUid, progress.chapterOffset, progress.progress.toFloat())
                    else -> reader.loadChapter(0, 0)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isUiAlive() && readerView === reader) {
                    reader.showChapterError("获取目录失败: ${e.message}")
                    reader.onChapterLoadFinished()
                }
            }
        }
    }

    fun loadChapterContent(chapterUid: Long, seq: Int) {
        val book = currentBook ?: return
        loadChapterJob?.cancel()
        loadChapterJob = scope.launch {
            try {
                val content = withContext(Dispatchers.IO) {
                    val (html, style, format) = api.chapterContent(book.bookId, chapterUid)
                    ChapterContent(html, style, format)
                }
                if (!isUiAlive() || currentBook?.bookId != book.bookId) return@launch
                readerView?.showChapterContent(content, seq)
                readerView?.nextChapterUid()?.let { nextUid ->
                    launch(Dispatchers.IO) {
                        try { api.chapterContent(book.bookId, nextUid) } catch (_: Exception) {}
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isUiAlive() && currentBook?.bookId == book.bookId) {
                    readerView?.showChapterError(e.message ?: "加载失败", seq)
                }
            } finally {
                if (isUiAlive() && currentBook?.bookId == book.bookId) {
                    readerView?.onChapterLoadFinished(seq)
                }
            }
        }
    }

    fun reportProgress(chapterUid: Long, percent: Int, chapterOffset: Int, format: String) {
        val book = currentBook ?: return
        ioScope.launch {
            try {
                val init = api.reportProgress(
                    book.bookId, chapterUid, percent, chapterOffset, format, isInit = true,
                )
                if (init.optInt("succ", 0) == 1) {
                    val token = init.optString("readerToken")
                    if (token.isNotEmpty()) {
                        api.reportProgress(
                            book.bookId, chapterUid, percent, chapterOffset, format,
                            isInit = false, readerToken = token,
                        )
                    }
                }
                android.util.Log.i("MainActivity", "进度已上报 ch=$chapterUid p=$percent")
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "进度上报失败: ${e.message}")
            }
        }
    }

    // ---------- 自动更新 ----------

    /** 正在后台下载的版本（null 表示没有） */
    @Volatile
    private var bgDownloading: UpdateInfo? = null

    fun maybeAutoCheckUpdate() {
        if (!Theme.autoCheckUpdate(this)) return
        scope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching { UpdateManager.fetchLatest() }.getOrNull()
            } ?: return@launch
            if (!isUiAlive()) return@launch
            if (!UpdateManager.isNewer(info.version, currentVersion())) {
                return@launch
            }
            if (info.version == Theme.ignoredUpdateVersion(this@MainActivity)) return@launch
            if (Theme.silentUpdate(this@MainActivity)) {
                startBackgroundDownload(info)
            } else {
                showUpdateDialog(info)
            }
        }
    }

    fun showUpdateDialog(info: UpdateInfo) {
        if (!isUiAlive() || updateDialog != null) return
        if (settingsDialog != null) closeSettings()
        lateinit var dialogRef: Dialog
        val view = UpdateDialog(
            this, info,
            onDownload = { startUpdateDownload(info, dialogRef) },
            onBackgroundDownload = {
                safeDismiss(dialogRef)
                startBackgroundDownload(info)
            },
            onCopyLink = {
                runCatching {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("WC-reader APK", info.apkUrl))
                }.onSuccess {
                    showToast("下载链接已复制，可用手机/电脑下载后传到电视")
                }.onFailure {
                    showToast("复制失败，请稍后重试")
                }
            },
            onIgnoreVersion = {
                Theme.setIgnoredUpdateVersion(this, info.version)
                showToast("已忽略 ${info.tag}")
                safeDismiss(dialogRef)
            },
            onDisableAutoCheck = {
                Theme.setAutoCheckUpdate(this, false)
                showToast("已关闭自动检查更新")
                safeDismiss(dialogRef)
            },
            onDismiss = { safeDismiss(dialogRef) },
        )
        val dialog = Dialog(
            this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
        )
        dialog.setContentView(view)
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnDismissListener { updateDialog = null }
        dialog.setOnShowListener { view.focusFirst() }
        dialogRef = dialog
        updateDialog = dialog
        try {
            dialog.show()
        } catch (_: Exception) {
            updateDialog = null
        }
    }

    private fun startUpdateDownload(
        info: UpdateInfo,
        dialog: Dialog,
    ) {
        val appCtx = applicationContext
        val contentView = dialog.findViewById<View>(android.R.id.content)
        val updateView = (contentView as? ViewGroup)?.getChildAt(0) as? UpdateDialog
        ioScope.launch {
            val file = UpdateManager.download(
                appCtx, info,
                onProgress = { pct ->
                    mainHandler.post {
                        if (isUiAlive() && dialog.isShowing) updateView?.setProgress(pct)
                    }
                },
                onStatus = { s ->
                    mainHandler.post {
                        if (isUiAlive() && dialog.isShowing) updateView?.setStatus(s)
                    }
                },
            )
            mainHandler.post {
                if (!isUiAlive()) return@post
                if (file != null) {
                    safeDismiss(dialog)
                    installApk(file)
                } else if (dialog.isShowing) {
                    updateView?.setDownloadFailed("下载失败：已尝试直连与加速线路。可点「复制下载链接」用其他设备下载")
                }
            }
        }
    }

    private var pendingInstallApk: File? = null

    private fun startBackgroundDownload(info: UpdateInfo) {
        if (bgDownloading != null) {
            showToast("正在后台下载新版本，请稍候")
            return
        }
        val appCtx = applicationContext
        bgDownloading = info
        showToast("正在后台下载 ${info.tag}…")
        ioScope.launch {
            val file = try {
                UpdateManager.download(
                    appCtx, info,
                    onProgress = { },
                    onStatus = { },
                )
            } finally {
                bgDownloading = null
            }
            mainHandler.post {
                if (!isUiAlive()) return@post
                if (file != null) {
                    showReadyDialog(info, file)
                } else {
                    showToast("后台下载失败，可在 设置 → 关于 中重试")
                }
            }
        }
    }

    private fun showReadyDialog(info: UpdateInfo, file: File) {
        if (!isUiAlive()) return
        if (settingsDialog != null) closeSettings()
        safeDismiss(updateDialog); updateDialog = null
        safeDismiss(readyDialog); readyDialog = null
        lateinit var dlg: Dialog
        fun btn(text: String, primary: Boolean, onClick: () -> Unit): TextView =
            TextView(this).apply {
                this.text = text
                textSize = 17f
                gravity = Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = true
                setPadding(24, 14, 24, 14)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = 20 }
                background = GradientDrawable().apply {
                    cornerRadius = 24f
                    setColor(if (primary) 0xFF2E4F78.toInt() else 0xFF232329.toInt())
                    setStroke(2, if (primary) 0xFF4A90D9.toInt() else 0xFF2E2E36.toInt())
                }
                setOnClickListener { onClick() }
                setOnFocusChangeListener { v, has ->
                    (v as TextView).setTextColor(0xFFFFFFFF.toInt())
                    v.background = GradientDrawable().apply {
                        cornerRadius = 24f
                        setColor(if (has) 0xFF4A90D9.toInt() else if (primary) 0xFF2E4F78.toInt() else 0xFF232329.toInt())
                        setStroke(2, if (has) 0xFFFFFFFF.toInt() else if (primary) 0xFF4A90D9.toInt() else 0xFF2E2E36.toInt())
                    }
                }
            }

        val title = TextView(this).apply {
            text = "新版本已下载"
            textSize = 22f
            setTextColor(0xFFEAEAEE.toInt())
        }
        val version = TextView(this).apply {
            text = "${info.tag}（当前 v${currentVersion()}）"
            textSize = 15f
            setTextColor(0xFF4A90D9.toInt())
            setPadding(0, 8, 0, 0)
        }
        val notes = TextView(this).apply {
            text = info.notes.trim().ifEmpty { "包含若干修复与改进。" }.take(300)
            textSize = 13f
            setTextColor(0xFF9A9AA2.toInt())
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 14, 0, 22)
        }
        val installBtn = btn("立即安装", true) {
            safeDismiss(dlg)
            installApk(file)
        }
        val laterBtn = btn("稍后", false) { safeDismiss(dlg) }
        val ignoreBtn = btn("忽略此版本", false) {
            Theme.setIgnoredUpdateVersion(this, info.version)
            safeDismiss(dlg)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 40, 48, 30)
            background = GradientDrawable().apply {
                setColor(0xFF1B1B1F.toInt())
                cornerRadius = 36f
                setStroke(2, 0x22FFFFFF)
            }
            addView(title)
            addView(version)
            addView(notes)
            addView(installBtn)
            addView(laterBtn)
            addView(ignoreBtn)
        }
        val container = FrameLayout(this).apply {
            setBackgroundColor(0xC8000000.toInt())
            addView(card, FrameLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.44f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ))
        }
        dlg = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        dlg.setContentView(container)
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.setOnDismissListener { readyDialog = null }
        readyDialog = dlg
        try {
            dlg.show()
            installBtn.requestFocus()
        } catch (_: Exception) {
            readyDialog = null
        }
    }

    /** 拉起系统安装器（兼容 API 21–34 及无未知来源设置页的电视系统） */
    private fun installApk(file: File) {
        try {
            if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                try {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName"),
                    )
                    pendingInstallApk = file
                    showToast("请允许 WC-reader 安装应用，返回后自动继续")
                    startActivity(permIntent)
                    return
                } catch (_: ActivityNotFoundException) {
                    // 部分电视/投影仪裁剪了未知来源设置页，直接尝试拉起系统安装器
                    pendingInstallApk = null
                } catch (_: Exception) {
                    pendingInstallApk = null
                }
            }
            pendingInstallApk = null
            val extRoot = getExternalFilesDir(null)?.absolutePath
            val uri: Uri = if (Build.VERSION.SDK_INT < 24 && extRoot != null && file.absolutePath.startsWith(extRoot)) {
                Uri.fromFile(file)
            } else {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            showToast("无法启动安装器：${e.message}")
        }
    }

    // ---------- 账号 ----------

    fun currentVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (_: Exception) {
        "?"
    }

    // ---------- 崩溃日志 ----------

    /** 记录未捕获异常到 files/crash_last.txt，整个进程仅安装一次 */
    private fun installCrashLogger() {
        if (!crashLoggerInstalled.compareAndSet(false, true)) return
        val appCtx = applicationContext
        val ver = currentVersion()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val head = "$ts  ${Build.MANUFACTURER} ${Build.MODEL} " +
                    "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) v$ver\n"
                File(appCtx.filesDir, "crash_last.txt")
                    .writeText(head + android.util.Log.getStackTraceString(e))
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(t, e) ?: android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    fun showCrashLog() {
        val f = File(filesDir, "crash_last.txt")
        val text = runCatching {
            if (f.exists()) f.readText().takeLast(6000) else "暂无崩溃记录"
        }.getOrDefault("读取崩溃日志失败")
        showInfoDialog("上次崩溃日志", text)
    }

    fun checkForUpdate(onResult: (String) -> Unit) {
        if (bgDownloading != null) {
            onResult("正在后台下载新版本，请稍候")
            return
        }
        scope.launch {
            onResult("正在检查更新…")
            val info = withContext(Dispatchers.IO) {
                runCatching { UpdateManager.fetchLatest() }.getOrNull()
            }
            if (!isUiAlive()) return@launch
            val cur = currentVersion()
            if (info == null) {
                onResult("检查更新失败，请检查网络")
                if (settingsDialog != null) closeSettings()
                showInfoDialog("检查更新失败", "无法连接 GitHub Releases，请检查网络后重试。")
                return@launch
            }
            if (!UpdateManager.isNewer(info.version, cur)) {
                onResult("已是最新版本 v$cur")
                if (settingsDialog != null) closeSettings()
                showInfoDialog("检查更新", "当前已是最新版本 v$cur")
                return@launch
            }
            showUpdateDialog(info)
        }
    }

    fun speedTestUpdate(onDone: (String) -> Unit) {
        val appCtx = applicationContext
        scope.launch {
            onDone("正在测试下载线路，请稍候…")
            val info = withContext(Dispatchers.IO) {
                runCatching { UpdateManager.fetchLatest() }.getOrNull()
            }
            if (!isUiAlive()) return@launch
            if (info == null) {
                onDone("测速失败：无法获取最新版本信息")
                return@launch
            }
            val best = withContext(Dispatchers.IO) {
                UpdateManager.measureAndSave(appCtx, info.apkUrl)
            }
            if (!isUiAlive()) return@launch
            onDone(
                if (best != null) {
                    "最快线路：${best.source.label}（${best.kbPerSec} KB/s），已记住"
                } else {
                    "测速失败：所有线路均不可用"
                },
            )
        }
    }

    /** 通用信息弹窗：正文支持 ScrollView 滚动，底部按钮始终可见可聚焦 */
    fun showInfoDialog(title: String, message: String) {
        if (!isUiAlive()) return
        safeDismiss(infoDialog); infoDialog = null
        lateinit var dlg: Dialog
        val titleView = TextView(this).apply {
            text = title
            textSize = 22f
            setTextColor(0xFFEAEAEE.toInt())
        }
        val msgView = TextView(this).apply {
            text = message
            textSize = 15f
            setTextColor(0xFF9A9AA2.toInt())
            setLineSpacing(6f, 1.2f)
            setPadding(0, dip(12), 0, dip(16))
        }
        val maxMsgH = (resources.displayMetrics.heightPixels * 0.55f).toInt()
        val msgScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(
                    widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(maxMsgH, MeasureSpec.AT_MOST),
                )
            }
        }.apply {
            isFocusable = true
            isFocusableInTouchMode = true
            addView(msgView, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        val ok = TextView(this).apply {
            text = "知道了"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(0xFFEAEAEE.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dip(24), dip(12), dip(24), dip(12))
            background = GradientDrawable().apply {
                cornerRadius = dip(16).toFloat()
                setColor(0xFF232329.toInt())
                setStroke(dip(1), 0xFF2E2E36.toInt())
            }
            setOnClickListener { safeDismiss(dlg) }
            setOnFocusChangeListener { v, has ->
                (v as TextView).setTextColor(if (has) 0xFFFFFFFF.toInt() else 0xFFEAEAEE.toInt())
                v.background = GradientDrawable().apply {
                    cornerRadius = dip(16).toFloat()
                    setColor(if (has) 0xFF4A90D9.toInt() else 0xFF232329.toInt())
                    setStroke(dip(1), if (has) 0xFFFFFFFF.toInt() else 0xFF2E2E36.toInt())
                }
            }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dip(32), dip(26), dip(32), dip(24))
            background = GradientDrawable().apply {
                setColor(0xFF1B1B1F.toInt())
                cornerRadius = dip(20).toFloat()
                setStroke(dip(1), 0x22FFFFFF)
            }
            addView(titleView)
            addView(msgScroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dip(6); bottomMargin = dip(14) })
            addView(ok)
        }
        val container = FrameLayout(this).apply {
            setBackgroundColor(0xC8000000.toInt())
            addView(card, FrameLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.52f).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ))
        }
        dlg = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        dlg.setContentView(container)
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        msgScroll.smoothScrollBy(0, -dip(120)); return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        msgScroll.smoothScrollBy(0, dip(120)); return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        safeDismiss(dlg); return@setOnKeyListener true
                    }
                }
            }
            false
        }
        dlg.setOnDismissListener { infoDialog = null }
        infoDialog = dlg
        try {
            dlg.show()
            ok.requestFocus()
        } catch (_: Exception) {
            infoDialog = null
        }
    }

    fun accountVid(): String {
        val m = Regex("wr_vid=(\\d+)").find(api.cookie)
        return m?.groupValues?.get(1) ?: ""
    }

    fun logout() {
        api.cookie = ""
        android.widget.Toast.makeText(this, "已退出登录", android.widget.Toast.LENGTH_SHORT).show()
        startQrLogin()
    }

    fun showAccountPanel() {
        showThemePanel(ThemePanel.TAB_ACCOUNT)
    }

    // ---------- 工具 ----------

    fun showToast(text: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { showToast(text) }
            return
        }
        if (!isUiAlive() || !::root.isInitialized) return
        activeToastView?.let { old ->
            old.animate().cancel()
            root.removeView(old)
            activeToastView = null
        }
        val tv = TextView(this).apply {
            this.text = text
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(dip(24), dip(12), dip(24), dip(12))
            background = GradientDrawable().apply {
                setColor(0xCC000000.toInt())
                cornerRadius = dip(10f).toFloat()
            }
        }
        activeToastView = tv
        root.addView(tv, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))
        tv.animate().alpha(0f).setStartDelay(900).setDuration(400).withEndAction {
            root.removeView(tv)
            if (activeToastView === tv) activeToastView = null
        }
    }

    private fun dip(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dip(v: Float): Int = (v * resources.displayMetrics.density).toInt()
}
