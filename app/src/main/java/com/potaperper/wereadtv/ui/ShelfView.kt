package com.potaperper.wereadtv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.potaperper.wereadtv.model.Book
import com.potaperper.wereadtv.util.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import android.util.LruCache

/**
 * 书架页：封面网格，遥控器焦点导航由 RecyclerView 原生处理。
 */
class ShelfView(
    private val activity: MainActivity,
    private val onBookClick: (Book) -> Unit,
) : FrameLayout(activity) {

    private val books = mutableListOf<Book>()
    private val adapter = BookAdapter()
    private val hintText: TextView
    private lateinit var titleView: TextView
    private lateinit var refreshBtn: TextView
    private lateinit var settingsBtn: TextView
    private lateinit var headerBox: LinearLayout
    private lateinit var recyclerView: RecyclerView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(4)
    private val maxCacheBytes = minOf(
        16 * 1024 * 1024,
        (Runtime.getRuntime().maxMemory() / 10).toInt(),
    ).coerceAtLeast(4 * 1024 * 1024)
    private val coverCache = object : LruCache<String, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    init {
        val bg = Theme.bgColor(activity)
        setBackgroundColor(bg)
        val fg = Theme.fgColor(bg)
        val secondary = Theme.secondaryColor(bg)

        // ---- 顶栏：两行标题 + 图标按钮 ----
        val title = TextView(activity).apply {
            text = "WC-reader"
            textSize = 30f
            setTextColor(fg)
            letterSpacing = 0.04f
        }
        titleView = title
        val subtitle: TextView

        val refreshBtnLocal = pillButton(activity, "⟳  刷新书架") { activity.refreshShelfFromUi() }
        val settingsBtnLocal = pillButton(activity, "⚙  设置") { activity.showThemePanel() }
        refreshBtn = refreshBtnLocal
        settingsBtn = settingsBtnLocal

        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
        }
        subtitle = TextView(activity).apply {
            text = "书架"
            textSize = 14f
            setTextColor(secondary)
            setPadding(0, dip(2), 0, 0)
            letterSpacing = 0.08f
        }
        titleCol.addView(subtitle)
        hintText = subtitle

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dip(40), dip(22), dip(40), dip(14))
            addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(refreshBtn)
            addView(space(activity, dip(14)))
            addView(settingsBtn)
        }

        // 标题栏容器：与页面同底色、无分隔线/阴影，滚动时由容器裁切保证不覆盖标题
        headerBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            addView(topRow)
        }

        val recycler = RecyclerView(activity).apply {
            layoutManager = GridLayoutManager(activity, 6)
            adapter = this@ShelfView.adapter
            // 上下留出空间，缩放的焦点框/光晕不被裁切
            setPadding(dip(24), dip(12), dip(24), dip(20))
            clipToPadding = false
            clipChildren = false
        }
        recyclerView = recycler

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // 内容裁切在容器内：滚动时书籍不会绘到标题栏上
            clipChildren = true
            addView(headerBox)
            addView(
                recycler,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
                ),
            )
        }
        addView(column)
    }

    /** 顶栏胶囊按钮：半透明底 + 细边框；焦点时强调色填充 */
    private fun pillButton(activity: MainActivity, text: String, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 15f
            setPadding(dip(22), dip(10), dip(22), dip(10))
            isFocusable = true
            isFocusableInTouchMode = true
            applyPillStyle(this, focused = false)
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, hasFocus ->
                applyPillStyle(v as TextView, hasFocus)
                v.animate().scaleX(if (hasFocus) 1.04f else 1f)
                    .scaleY(if (hasFocus) 1.04f else 1f).setDuration(120).start()
            }
        }

    private fun applyPillStyle(v: TextView, focused: Boolean) {
        val bg = Theme.bgColor(activity)
        val dark = Theme.isDark(bg)
        val fg = Theme.fgColor(bg)
        v.setTextColor(if (focused) 0xFFFFFFFF.toInt() else fg)
        v.background = GradientDrawable().apply {
            cornerRadius = dip(22).toFloat()
            if (focused) {
                setColor(if (dark) 0xFF4A90D9.toInt() else 0xFF2E6FC4.toInt())
                setStroke(dip(1), 0x66FFFFFF)
            } else {
                setColor(if (dark) 0x14FFFFFF else 0x0D000000)
                setStroke(dip(1), if (dark) 0x33FFFFFF else 0x22000000)
            }
        }
    }

    private fun space(activity: MainActivity, size: Int): View =
        FrameLayout(activity).apply { layoutParams = LinearLayout.LayoutParams(size, 1) }

    /** 焦点变化时重绘按钮描边（主题切换后调用） */
    private fun redrawPillButtons() {
        // 描边色在焦点监听器里按当前焦点态生成；这里仅触发主题色刷新
        refreshTheme()
    }

    fun setBooks(list: List<Book>) {
        books.clear()
        books.addAll(list)
        adapter.notifyDataSetChanged()
        hintText.text = if (list.isEmpty()) "书架为空" else "共 ${list.size} 本"
        if (list.isNotEmpty()) {
            // 列表就绪后把焦点落到第一个封面，遥控器立即可用
            post { recyclerView.requestFocus() }
        }
    }

    /** 从设置面板返回时，把焦点交回书籍网格 */
    fun focusGrid() {
        recyclerView.requestFocus()
    }

    fun showError(msg: String) {
        hintText.text = "加载失败: $msg"
    }

    /** 主题变化时刷新文字颜色（封面在 RecyclerView 内重绑时也会取新色） */
    fun refreshTheme() {
        val bg = Theme.bgColor(activity)
        titleView.setTextColor(Theme.fgColor(bg))
        hintText.setTextColor(Theme.secondaryColor(bg))
        headerBox.setBackgroundColor(bg)
        applyPillStyle(refreshBtn, refreshBtn.hasFocus())
        applyPillStyle(settingsBtn, settingsBtn.hasFocus())
        adapter.notifyDataSetChanged()
    }

    inner class BookAdapter : RecyclerView.Adapter<BookViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BookViewHolder {
            return BookViewHolder(BookCell(parent.context))
        }

        override fun getItemCount(): Int = books.size

        override fun onBindViewHolder(holder: BookViewHolder, position: Int) {
            holder.bind(books[position])
        }
    }

    inner class BookViewHolder(val cell: BookCell) : RecyclerView.ViewHolder(cell) {
        fun bind(book: Book) {
            cell.bind(book)
            cell.setOnClickListener { onBookClick(book) }
        }
    }

    inner class BookCell(context: Context) : LinearLayout(context) {
        private val cover = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            // 占位透明：封面加载前不显示灰色底块
            setImageDrawable(null)
            // 封面圆角
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, dip(10).toFloat())
                }
            }
        }
        private val titleView = TextView(context).apply {
            textSize = 13f
            maxLines = 1
            setPadding(0, dip(8), 0, 0)
        }

        init {
            orientation = VERTICAL
            setPadding(dip(8), dip(8), dip(8), dip(8))
            isFocusable = true
            isClickable = true
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            // 焦点框：明亮描边 + 微放大，深浅背景都清晰
            // View.setForeground 是 API 23+，低版本退化为 background
            setFocusFrame(GradientDrawable().apply {
                setColor(0x00000000)
                cornerRadius = dip(12).toFloat()
                setStroke(0, 0)
            })
            setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.06f else 1f)
                    .scaleY(if (hasFocus) 1.06f else 1f)
                    .translationZ(if (hasFocus) dip(10).toFloat() else 0f)
                    .setDuration(140).start()
                setFocusFrame(GradientDrawable().apply {
                    setColor(if (hasFocus) 0x1AFFFFFF else 0x00000000)
                    cornerRadius = dip(12).toFloat()
                    setStroke(dip(3), if (hasFocus) 0xFFFFFFFF.toInt() else 0)
                })
            }
            addView(cover, LayoutParams(dip(150), dip(210)))
            addView(titleView, LayoutParams(dip(150), ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        private fun setFocusFrame(d: GradientDrawable) {
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                foreground = d
            } else {
                background = d
            }
        }

        fun bind(book: Book) {
            titleView.text = book.title
            titleView.setTextColor(Theme.fgColor(Theme.bgColor(activity)))
            cover.tag = book.cover
            val cached = coverCache.get(book.cover)
            if (cached != null) {
                cover.setImageBitmap(cached)
            } else {
                cover.setImageDrawable(null)
                loadCoverAsync(book.cover, cover)
            }
        }
    }

    private fun loadCoverAsync(url: String, view: ImageView) {
        if (released || url.isEmpty()) return
        view.tag = url
        ioExecutor.execute {
            if (released) return@execute
            var conn: HttpURLConnection? = null
            val bmp = try {
                val c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = 8000
                c.readTimeout = 15000
                c.setRequestProperty("User-Agent", "Mozilla/5.0")
                val bytes = c.inputStream.use { ins ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    val maxBytes = 2 * 1024 * 1024
                    var total = 0
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) return@use null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: return@execute
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                val targetW = 300
                val targetH = 420
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    while (bounds.outWidth / sample > targetW * 2 || bounds.outHeight / sample > targetH * 2) {
                        sample *= 2
                    }
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } catch (_: Throwable) {
                null
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            if (released) return@execute
            if (bmp != null) coverCache.put(url, bmp)
            mainHandler.post {
                if (!released && view.tag == url) view.setImageBitmap(bmp)
            }
        }
    }

    private var released = false

    fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        try { ioExecutor.shutdownNow() } catch (_: Exception) {}
        try { coverCache.evictAll() } catch (_: Exception) {}
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    activity.moveTaskToBack(true)
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    activity.openSettingsFromShelf()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun dip(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dip(v: Float): Int = (v * resources.displayMetrics.density).toInt()
}
