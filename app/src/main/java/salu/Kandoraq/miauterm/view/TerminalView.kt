package salu.Kandoraq.miauterm.view

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.Typeface
import android.text.InputType
import android.os.Build
import android.media.AudioManager
import android.media.ToneGenerator
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.SurroundingText
import androidx.annotation.RequiresApi
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import android.system.Os
import salu.Kandoraq.Miauterm.R
import salu.Kandoraq.miauterm.emulator.KeyMapper
import salu.Kandoraq.miauterm.emulator.TerminalBuffer
import salu.Kandoraq.miauterm.emulator.TerminalColor
import salu.Kandoraq.miauterm.emulator.TerminalEmulator
import salu.Kandoraq.miauterm.emulator.TerminalRow
import salu.Kandoraq.miauterm.emulator.TerminalSearch
import salu.Kandoraq.miauterm.session.TerminalSession
import kotlin.concurrent.withLock
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class TerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onSessionChanged: (() -> Unit)? = null

    var session: TerminalSession? = null
        set(value) {
            val previous = field
            field?.onRedraw = null
            field?.emulator?.onScreenUpdate = null
            field?.emulator?.onBell = null
            field = value
            value?.onRedraw = { postInvalidate() }
            value?.emulator?.onScreenUpdate = onEmulatorScreenUpdate
            value?.emulator?.onBell = { playBell() }
            if (previous !== value) {
                scrollOffset = 0
                clearSelection()
                selectionHistoryAnchor = historySize
                accessibilityText = ""
                previous?.setFocused(false)
                value?.setFocused(hasWindowFocus())
                cursorBlinkOn = true
                onSessionChanged?.invoke()
            }
            isCtrlPressed = false
            isAltPressed = false
            searchHits = emptyList()
            searchIndex = -1
            searchQuery = ""
            urlHits = emptyList()
            urlRefreshCounter = 0
            updateTerminalDimensions()
            refreshAccessibilityText()
            onSearchChanged?.invoke("", -1, 0)
            postInvalidate()
        }


    private val screenUpdatePosted = AtomicBoolean(false)
    private val searchScanPending = AtomicBoolean(false)
    private val urlScanPending = AtomicBoolean(false)
    private val searchScanGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val searchScanOwner = java.util.concurrent.atomic.AtomicInteger(0)
    private val urlScanGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val urlScanOwner = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var terminalScanExecutor: java.util.concurrent.ExecutorService? = null
    private val onEmulatorScreenUpdate: () -> Unit = {
        if (screenUpdatePosted.compareAndSet(false, true)) {
            val posted = post {
                screenUpdatePosted.set(false)
                urlRefreshCounter++
                if (urlRefreshCounter % URL_REFRESH_CADENCE == 0) {
                    try { refreshUrlLinks() } catch (_: Exception) {}
                    if (searchQuery.isNotEmpty()) {
                        try { refreshSearchHighlights() } catch (_: Exception) {}
                    }
                }
                postScreenUpdate()
            }
            if (!posted) screenUpdatePosted.set(false)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        session?.onRedraw = { postInvalidate() }
        session?.emulator?.onScreenUpdate = onEmulatorScreenUpdate
        updateTerminalDimensions()
        postInvalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        scroller.abortAnimation()
        removeCallbacks(flingRunnable)
        selectionAutoScrollDirection = 0
        removeCallbacks(selectionAutoScrollRunnable)
        removeCallbacks(syncUpdateTimeoutRunnable)
        stopCursorBlink()
        hideActionPopup()
        jumpPillPressed = false
        isSelecting = false
        session?.setFocused(false)
        session?.onRedraw = null
        session?.emulator?.onBell = null
        clipboardExecutor?.shutdownNow()
        clipboardExecutor = null
        session?.emulator?.onScreenUpdate = null
        searchScanGeneration.incrementAndGet()
        urlScanGeneration.incrementAndGet()
        synchronized(this) {
            terminalScanExecutor?.shutdownNow()
            terminalScanExecutor = null
        }
        searchScanPending.set(false)
        urlScanPending.set(false)
    }

    private fun scanExecutor(): java.util.concurrent.ExecutorService = synchronized(this) {
        terminalScanExecutor?.takeIf { !it.isShutdown } ?: java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Miauterm-TerminalScan").apply { isDaemon = true }
        }.also { terminalScanExecutor = it }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        session?.setFocused(hasWindowFocus)
        if (hasWindowFocus) invalidate() else stopCursorBlink()
    }

    private fun playBell() {
        post {
            runCatching {
                val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60)
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
                postDelayed({ tone.release() }, 200)
            }
        }
    }

    private fun postScreenUpdate() {
        refreshAccessibilityText()
        val wait = session?.emulator?.synchronizedUpdateRemainingMs() ?: 0L
        removeCallbacks(syncUpdateTimeoutRunnable)
        if (wait > 0L) {
            postDelayed(syncUpdateTimeoutRunnable, wait)
        } else {
            requestRedraw()
        }
    }

    private var accessibilityText = ""

    private fun refreshAccessibilityText() {
        val emulator = session?.emulator ?: run {
            accessibilityText = ""
            return
        }
        if (!emulator.lock.tryLock()) return
        try {
            val buffer = emulator.buffer
            val snapshot = StringBuilder()
            for (r in 0 until rows) {
                val line = buffer.getVisibleRow(r, scrollOffset).getText()
                if (line.isNotEmpty()) snapshot.append(line).append('\n')
            }
            accessibilityText = snapshot.toString().trimEnd()
        } finally {
            emulator.lock.unlock()
        }
    }

    private val syncUpdateTimeoutRunnable = Runnable { postScreenUpdate() }

    private val redrawPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val redrawRunnable = Runnable {
        redrawPending.set(false)
        invalidate()
    }

    private fun requestRedraw() {
        if (redrawPending.compareAndSet(false, true) && !post(redrawRunnable)) {
            redrawPending.set(false)
        }
    }

    companion object {
        const val CURSOR_BLINK_MS = 500L
        const val EDGE_SLOP_DP = 36f
        private const val URL_REFRESH_CADENCE = 90
        private const val MAX_CLIPBOARD_IMAGE_BYTES = 20L * 1024 * 1024
        private const val CURSOR_LEFT = "\u001b[D"
    }

    private var cursorBlinkOn = true
    private var isCursorBlinkScheduled = false

    private val cursorBlinkRunnable = object : Runnable {
        override fun run() {
            if (session?.emulator?.isCursorBlinking != true || !hasWindowFocus()) {
                stopCursorBlink()
                return
            }
            cursorBlinkOn = !cursorBlinkOn
            invalidate()
            postDelayed(this, CURSOR_BLINK_MS)
        }
    }

    private fun stopCursorBlink() {
        removeCallbacks(cursorBlinkRunnable)
        isCursorBlinkScheduled = false
        if (!cursorBlinkOn) {
            cursorBlinkOn = true
            invalidate()
        }
    }

    private fun restartCursorBlink() {
        if (!isCursorBlinkScheduled) return
        removeCallbacks(cursorBlinkRunnable)
        cursorBlinkOn = true
        postDelayed(cursorBlinkRunnable, CURSOR_BLINK_MS)
        invalidate()
    }

    private val cursorThickness = 2f * resources.displayMetrics.density

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 28f

        fontFeatureSettings = "'liga' 0, 'clig' 0, 'calt' 0, 'kern' 0"
    }

    private val bgPaint = Paint()
    private val cursorPaint = Paint().apply {
        color = TerminalColor.CURSOR_COLOR
    }

    var isSelecting = false
        private set
    var selectStartRow = 0
    var selectStartCol = 0
    var selectEndRow = 0
    var selectEndCol = 0
    private var selectionHistoryAnchor = 0

    private enum class ActiveHandle {
        NONE, START, END
    }
    private var activeHandle = ActiveHandle.NONE

    private var selectionAutoScrollDirection = 0
    private var lastSelectionTouchX = 0f
    private var lastSelectionTouchY = 0f

    private val selectionAutoScrollRunnable = object : Runnable {
        override fun run() {
            if (activeHandle == ActiveHandle.NONE || !isSelecting || selectionAutoScrollDirection == 0) {
                return
            }

            val linesToScroll = if (selectionAutoScrollDirection > 0) {
                if (lastSelectionTouchY <= 0f) 2 else 1
            } else {
                if (lastSelectionTouchY >= height) 2 else 1
            }

            val oldOffset = scrollOffset
            val newOffset = if (selectionAutoScrollDirection > 0) {
                (scrollOffset + linesToScroll).coerceIn(0, historySize)
            } else {
                (scrollOffset - linesToScroll).coerceIn(0, historySize)
            }

            if (newOffset != oldOffset) {
                scrollOffset = newOffset
                if (activeHandle == ActiveHandle.START) {
                    selectStartRow = screenYToBufferRow(lastSelectionTouchY)
                    selectStartCol = screenXToCol(lastSelectionTouchX)
                } else if (activeHandle == ActiveHandle.END) {
                    selectEndRow = screenYToBufferRow(lastSelectionTouchY)
                    selectEndCol = screenXToCol(lastSelectionTouchX)
                }
                invalidate()
                postDelayed(this, 40L)
            } else {
                selectionAutoScrollDirection = 0
            }
        }
    }

    private val selectionBgPaint = Paint().apply {
        color = selectionBackground(Chrome.palette.dark, TerminalColor.DEFAULT_BG, Chrome.palette.accent)
        style = Paint.Style.FILL
    }
    private val searchMatchPaint = Paint().apply {
        color = Chrome.mix(TerminalColor.DEFAULT_BG, TerminalColor.DEFAULT_FG, 0.25f)
        style = Paint.Style.FILL
    }
    private val searchCurrentPaint = Paint().apply {
        color = TerminalColor.ANSI_COLORS[3]
        style = Paint.Style.FILL
    }
    private val linkUnderlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Chrome.palette.accent
        strokeWidth = 2f
    }
    private val selectionHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Chrome.palette.accent
        style = Paint.Style.FILL
    }
    private val selectionHandleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Chrome.palette.outline
        style = Paint.Style.STROKE
        strokeWidth = max(1f, resources.displayMetrics.density)
    }

    private val scrollThumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val jumpPillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val jumpPillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val jumpArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val jumpPillRect = RectF()
    private var jumpPillPressed = false

    private var actionPopup: PopupWindow? = null
    private val pinHandlePath = Path()

    private val wideWidths = HashMap<Int, Float>()

    private val blockPaint = Paint().apply { style = Paint.Style.FILL }
    private val astralChars = CharArray(2)

    var charWidth = 0f
        private set
    var charHeight = 0f
        private set
    private var charBaseline = 0f

    private var isFixedPitch = true

    var rows = 24
        private set
    var cols = 80
        private set

    var scrollOffset = 0
        private set

    val historySize: Int
        get() = session?.emulator?.buffer?.history?.size ?: 0

    var onModifiersChanged: (() -> Unit)? = null

    var searchHits: List<TerminalBuffer.SearchHit> = emptyList()
        private set
    var searchIndex: Int = -1
        private set
    var searchQuery: String = ""
        private set
    var onSearchChanged: ((query: String, index: Int, total: Int) -> Unit)? = null

    var urlHits: List<TerminalSearch.UrlHit> = emptyList()
        private set
    var onUrlTapped: ((url: String) -> Unit)? = null
    private var urlRefreshCounter: Int = 0

    var isCtrlPressed = false
        set(value) {
            if (field != value) {
                field = value
                onModifiersChanged?.invoke()
            }
        }

    var isAltPressed = false
        set(value) {
            if (field != value) {
                field = value
                onModifiersChanged?.invoke()
            }
        }

    var isShiftPressed = false
        set(value) {
            if (field != value) {
                field = value
                onModifiersChanged?.invoke()
            }
        }

    private val scroller = OverScroller(context)
    private var scrollRemainder = 0f
    private var lastFlingY = 0

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (scroller.computeScrollOffset()) {
                if (session?.emulator?.buffer?.isAlternate == true) {
                    scroller.abortAnimation()
                    return
                }
                val currentY = scroller.currY
                val historySize = session?.emulator?.buffer?.history?.size ?: 0
                val deltaY = currentY - lastFlingY
                lastFlingY = currentY

                val totalDelta = deltaY + scrollRemainder
                val lines = (totalDelta / charHeight).toInt()
                scrollRemainder = totalDelta - (lines * charHeight)

                if (lines != 0) {
                    val newOffset = (scrollOffset + lines).coerceIn(0, historySize)
                    if (newOffset != scrollOffset) {
                        scrollOffset = newOffset
                        invalidate()
                    } else {
                        scroller.abortAnimation()
                        return
                    }
                }

                if (!scroller.isFinished) {
                    postOnAnimation(this)
                }
            }
        }
    }

    private fun dispatchScrollOrFling(lines: Int, touchX: Float, touchY: Float): Boolean {
        val session = this.session ?: return false
        val emulator = session.emulator
        val isMouseActive = emulator.isMouseTrackingActive
        val isAlternate = emulator.buffer.isAlternate

        if (isMouseActive) {
            val cols = emulator.buffer.cols
            val rows = emulator.buffer.rows
            val col = ((touchX / charWidth) + 1).toInt().coerceIn(1, cols)
            val row = ((touchY / charHeight) + 1).toInt().coerceIn(1, rows)
            val isUp = lines > 0
            val count = kotlin.math.abs(lines)
            val bytes = java.io.ByteArrayOutputStream()
            val sequence = emulator.getMouseScrollBytes(isUp, col, row)
            repeat(count) { bytes.write(sequence) }
            session.write(bytes.toByteArray())
            return true
        } else if (isAlternate) {
            val isAppCursor = emulator.isApplicationCursorKeys
            val upSeq = if (isAppCursor) "\u001bOA" else "\u001b[A"
            val downSeq = if (isAppCursor) "\u001bOB" else "\u001b[B"
            val seq = if (lines > 0) upSeq else downSeq
            val count = kotlin.math.abs(lines)
            val sb = StringBuilder()
            for (i in 0 until count) {
                sb.append(seq)
            }
            session.write(sb.toString())
            return true
        }
        return false
    }

    private var pinchStartSp = 0f
    private var pinchScale = 1f
    private var touchHadTwoFingers = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinchStartSp = terminalTextSizeSp
            pinchScale = 1f
            scroller.abortAnimation()
            removeCallbacks(flingRunnable)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinchScale *= detector.scaleFactor
            val sp = pinchTextSize(pinchStartSp, pinchScale)
            if (sp != terminalTextSizeSp) setTerminalTextSize(sp)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            if (terminalTextSizeSp != pinchStartSp) onTextSizeChangedByPinch?.invoke(terminalTextSizeSp)
        }
    }).apply {

        isQuickScaleEnabled = false
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.abortAnimation()
            removeCallbacks(flingRunnable)
            return true
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            if (isSelecting) return false
            if (isEdgeDrag) return false
            scroller.abortAnimation()
            removeCallbacks(flingRunnable)

            val emulator = session?.emulator
            val isSpecialScroll = emulator != null && (emulator.isMouseTrackingActive || emulator.buffer.isAlternate)
            if (isSpecialScroll) {
                val totalDelta = -distanceY + scrollRemainder
                val lines = (totalDelta / charHeight).toInt()
                scrollRemainder = totalDelta - (lines * charHeight)

                if (lines != 0) {
                    return dispatchScrollOrFling(lines, e2.x, e2.y)
                }
                return false
            }

            val historySize = session?.emulator?.buffer?.history?.size ?: 0
            if (historySize == 0 && scrollOffset == 0) return false

            val totalDelta = -distanceY + scrollRemainder
            val lines = (totalDelta / charHeight).toInt()
            scrollRemainder = totalDelta - (lines * charHeight)

            if (lines != 0) {
                val newOffset = (scrollOffset + lines).coerceIn(0, historySize)
                if (newOffset != scrollOffset) {
                    scrollOffset = newOffset
                    invalidate()
                    return true
                }
            }
            return false
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            if (isSelecting) return false
            val emulator = session?.emulator
            val isSpecialScroll = emulator != null && (emulator.isMouseTrackingActive || emulator.buffer.isAlternate)
            if (isSpecialScroll) {
                val lines = (velocityY / (charHeight * 8)).toInt().coerceIn(-10, 10)
                if (lines != 0) {
                    return dispatchScrollOrFling(lines, e2.x, e2.y)
                }
                return false
            }

            val historySize = session?.emulator?.buffer?.history?.size ?: 0
            if (historySize == 0 && scrollOffset == 0) return false

            scroller.abortAnimation()
            removeCallbacks(flingRunnable)

            val scaledVelocity = (velocityY * 0.55f).toInt()
            lastFlingY = 0
            scrollRemainder = 0f

            scroller.fling(
                0, 0,
                0, scaledVelocity,
                0, 0,
                -Int.MAX_VALUE, Int.MAX_VALUE
            )
            postOnAnimation(flingRunnable)
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (scrollOffset > 0 && !jumpPillRect.isEmpty && jumpPillRect.contains(e.x, e.y)) {
                scrollOffset = 0
                invalidate()
                return true
            }
            if (isSelecting) {
                clearSelection()
            }
            if (handleUrlTap(e.x, e.y)) {
                return true
            }
            requestFocus()
            showKeyboard()

            val emulator = session?.emulator
            if (emulator != null && emulator.isMouseTrackingActive) {
                val cols = emulator.buffer.cols
                val rows = emulator.buffer.rows
                val col = ((e.x / charWidth) + 1).toInt().coerceIn(1, cols)
                val row = ((e.y / charHeight) + 1).toInt().coerceIn(1, rows)
                session?.write(emulator.getMouseClickBytes(button = 0, col = col, row = row))
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            startSelectionAt(e.x, e.y)
        }
    })

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        measureCharDimensions()
    }

    var terminalTextSizeSp = 11f
        private set

    var onTextSizeChangedByPinch: ((Float) -> Unit)? = null

    fun setTerminalTextSize(sp: Float) {
        terminalTextSizeSp = sp
        val px = sp * resources.displayMetrics.density * resources.configuration.fontScale
        textPaint.textSize = px
        measureCharDimensions()
        updateTerminalDimensions()
        invalidate()
    }

    private var currentFontKey: String = "jetbrains_mono"
    private var cachedTypeface: Typeface? = null

    fun setTerminalFont(fontKey: String, forceReload: Boolean = false): String {
        if (!forceReload && fontKey != "custom" && fontKey == currentFontKey && cachedTypeface != null) {
            textPaint.typeface = cachedTypeface
            measureCharDimensions()
            updateTerminalDimensions()
            invalidate()
            return "${fontLabel(fontKey)} is active"
        }
        var source = ""
        var loadError: String? = null
        val tf = when (fontKey) {
            "jetbrains_mono" -> {
                try {
                    source = "bundled JetBrains Mono"
                    Typeface.createFromAsset(context.assets, "fonts/JetBrainsMono.ttf")
                } catch (e: Exception) {
                    loadError = e.message ?: e.javaClass.simpleName
                    Typeface.MONOSPACE
                }
            }
            "fira_code" -> {
                try {
                    source = "bundled Fira Code"
                    Typeface.createFromAsset(context.assets, "fonts/FiraCode.ttf")
                } catch (e: Exception) {
                    loadError = e.message ?: e.javaClass.simpleName
                    Typeface.MONOSPACE
                }
            }
            "custom" -> {
                val customFile = File(salu.Kandoraq.miauterm.runtime.Environment.getHomeDir(context), ".config/miauterm/font.ttf")
                if (customFile.exists() && customFile.canRead()) {
                    try {
                        source = customFile.absolutePath
                        Typeface.createFromFile(customFile)
                    } catch (e: Exception) {
                        loadError = "${customFile.absolutePath}: ${e.message ?: e.javaClass.simpleName}"
                        Typeface.MONOSPACE
                    }
                } else {
                    loadError = "Custom font not found or unreadable: ${customFile.absolutePath}"
                    Typeface.MONOSPACE
                }
            }
            "monospace" -> {
                source = "Android system monospace"
                Typeface.MONOSPACE
            }
            else -> {
                source = "Android system monospace (unknown font key: $fontKey)"
                Typeface.MONOSPACE
            }
        }
        currentFontKey = fontKey
        cachedTypeface = tf
        textPaint.typeface = tf
        measureCharDimensions()
        updateTerminalDimensions()
        invalidate()
        if (loadError != null) {
            android.util.Log.w("TerminalView", "Font fallback: $loadError")
            return "${fontLabel(fontKey)} unavailable; using system monospace. $loadError"
        }
        android.util.Log.i("TerminalView", "Loaded ${fontLabel(fontKey)} from $source")
        return "Loaded ${fontLabel(fontKey)} from $source"
    }

    private fun fontLabel(fontKey: String): String = when (fontKey) {
        "jetbrains_mono" -> "JetBrains Mono"
        "fira_code" -> "Fira Code"
        "custom" -> "custom font"
        "monospace" -> "system monospace"
        else -> fontKey
    }

    fun applyTheme() {
        cursorPaint.color = TerminalColor.CURSOR_COLOR

        selectionHandlePaint.color = Chrome.palette.accent
        selectionHandleStroke.color = Chrome.palette.outline
        selectionBgPaint.color = selectionBackground(Chrome.palette.dark, TerminalColor.DEFAULT_BG, Chrome.palette.accent)
        linkUnderlinePaint.color = Chrome.palette.accent
        searchMatchPaint.color = Chrome.mix(TerminalColor.DEFAULT_BG, TerminalColor.DEFAULT_FG, 0.25f)
        searchCurrentPaint.color = TerminalColor.ANSI_COLORS[3]
        invalidate()
    }

    private fun measureCharDimensions() {
        textPaint.getTextBounds("X", 0, 1, Rect())
        wideWidths.clear()
        charWidth = textPaint.measureText("M")
        isFixedPitch = kotlin.math.abs(textPaint.measureText("i") - charWidth) < 0.01f &&
            kotlin.math.abs(textPaint.measureText("W") - charWidth) < 0.01f &&
            kotlin.math.abs(textPaint.measureText(".") - charWidth) < 0.01f
        val fontMetrics = textPaint.fontMetrics
        charHeight = fontMetrics.bottom - fontMetrics.top
        charBaseline = -fontMetrics.top
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val previousOffset = scrollOffset
        val anchor = historySize - previousOffset
        super.onSizeChanged(w, h, oldw, oldh)
        updateTerminalDimensions()
        if (previousOffset > 0 && scrollOffset == 0) {
            scrollOffset = (historySize - anchor).coerceIn(0, historySize)
            refreshAccessibilityText()
        }
    }

    private fun updateTerminalDimensions() {
        if (width > 0 && height > 0 && charWidth > 0 && charHeight > 0) {
            val newCols = max(10, (width / charWidth).toInt())
            val newRows = max(4, (height / charHeight).toInt())
            if (newCols != cols || newRows != rows) {
                cols = newCols
                rows = newRows
                scrollOffset = 0
                session?.updateDimensions(rows, cols, width, height)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        canvas.drawColor(TerminalColor.DEFAULT_BG)

        val currentSession = session ?: return
        val emulator = currentSession.emulator
        val buffer = emulator.buffer

        if (!emulator.lock.tryLock()) {
            postInvalidateDelayed(16)
            return
        }
        try {
            val sel = if (isSelecting) getNormalizedSelection() else null
            for (r in 0 until rows) {
                val row = buffer.getVisibleRow(r, scrollOffset)
                val bufferRow = r - scrollOffset
                val y = r * charHeight
                val n = min(cols, row.cols)
                drawRowBackground(canvas, row, bufferRow, n, y, sel)
                drawRowText(canvas, row, bufferRow, n, y, sel)
            }

            if (isSelecting) {
                val norm = getNormalizedSelection()
                val minR = norm[0]
                val minC = norm[1]
                val maxR = norm[2]
                val maxC = norm[3]

                val startScreenR = minR + scrollOffset
                val endScreenR = maxR + scrollOffset
                val radius = 13f * resources.displayMetrics.density

                if (startScreenR in 0 until rows) {
                    val startX = minC * charWidth
                    val startY = (startScreenR + 1) * charHeight
                    drawPinHandle(canvas, startX, startY, isStart = true, radius)
                }

                if (endScreenR in 0 until rows) {
                    val endX = (maxC + 1) * charWidth
                    val endY = (endScreenR + 1) * charHeight
                    drawPinHandle(canvas, endX, endY, isStart = false, radius)
                }
            }

            val blinking = emulator.isCursorBlinking
            if (blinking && !isCursorBlinkScheduled && hasWindowFocus()) {
                isCursorBlinkScheduled = true
                postDelayed(cursorBlinkRunnable, CURSOR_BLINK_MS)
            }

            if (!isSelecting && scrollOffset == 0 && buffer.isCursorVisible && (cursorBlinkOn || !blinking)) {
                val cRow = buffer.cursorRow
                val cCol = buffer.cursorCol
                if (cRow in 0 until rows && cCol in 0 until cols && cRow in 0 until buffer.screen.size) {
                    val row = buffer.screen[cRow]

                    val col = if (row.hasWide && row.isTail(cCol)) cCol - 1 else cCol
                    val wide = row.hasWide && row.isWideHead(col)
                    val cursorX = col * charWidth
                    val cursorY = cRow * charHeight
                    val cursorWidth = if (wide) 2 * charWidth else charWidth
                    when (emulator.cursorShape) {
                        TerminalEmulator.CursorShape.BLOCK -> {
                            canvas.drawRect(cursorX, cursorY, cursorX + cursorWidth, cursorY + charHeight, cursorPaint)

                            val char = if (col in 0 until row.chars.size) row.chars[col] else ' '
                            if (char != ' ' && char != TerminalRow.WIDE_TAIL) {

                                setTextPaint(TerminalColor.DEFAULT_BG, bold = false, underline = false)
                                if (char == TerminalRow.ASTRAL) {
                                    drawAstral(canvas, row.astralAt(col), cursorX, cursorY, cursorY + charBaseline, TerminalColor.DEFAULT_BG)
                                } else if (wide) {
                                    drawWide(canvas, row.chars, col, cursorY + charBaseline)
                                } else if (!Character.isSurrogate(char)) {
                                    canvas.drawText(row.chars, col, 1, cursorX, cursorY + charBaseline, textPaint)
                                }
                            }
                        }
                        TerminalEmulator.CursorShape.UNDERLINE -> canvas.drawRect(
                            cursorX, cursorY + charHeight - cursorThickness, cursorX + cursorWidth, cursorY + charHeight, cursorPaint
                        )
                        TerminalEmulator.CursorShape.BAR -> canvas.drawRect(
                            cursorX, cursorY, cursorX + cursorThickness, cursorY + charHeight, cursorPaint
                        )
                    }
                }
            }
            drawScrollOverlay(canvas, buffer.history.size)
        } finally {
            emulator.lock.unlock()
        }
    }

    private fun drawScrollOverlay(canvas: Canvas, historyLines: Int) {
        if (scrollOffset <= 0 || historyLines <= 0 || isSelecting) {
            jumpPillRect.setEmpty()
            return
        }
        val d = resources.displayMetrics.density
        val p = Chrome.palette

        val trackTop = 6 * d
        val trackHeight = height - 12 * d
        val thumbHeight = max(28 * d, trackHeight * rows / (historyLines + rows).toFloat())
        val progress = 1f - scrollOffset.coerceAtMost(historyLines).toFloat() / historyLines
        val thumbTop = trackTop + (trackHeight - thumbHeight) * progress
        scrollThumbPaint.color = Chrome.withAlpha(p.accent, 150)
        canvas.drawRoundRect(width - 5 * d, thumbTop, width - 2 * d, thumbTop + thumbHeight, 1.5f * d, 1.5f * d, scrollThumbPaint)

        val pillWidth = 48 * d
        val pillHeight = 40 * d
        val pillRadius = 8 * d
        jumpPillRect.set(width - pillWidth - 14 * d, height - pillHeight - 14 * d, width - 14 * d, height - 14 * d)

        jumpPillPaint.color = if (jumpPillPressed) p.raisedHigh else p.raised
        canvas.drawRoundRect(jumpPillRect, pillRadius, pillRadius, jumpPillPaint)

        jumpPillBorderPaint.color = p.outline
        jumpPillBorderPaint.strokeWidth = max(1f, d)
        val inset = jumpPillBorderPaint.strokeWidth / 2f
        canvas.drawRoundRect(
            jumpPillRect.left + inset, jumpPillRect.top + inset,
            jumpPillRect.right - inset, jumpPillRect.bottom - inset,
            pillRadius, pillRadius, jumpPillBorderPaint
        )

        jumpArrowPaint.color = p.text
        jumpArrowPaint.textSize = 18 * d
        canvas.drawText("↓", jumpPillRect.centerX(), jumpPillRect.centerY() + 6.5f * d, jumpArrowPaint)
    }

    private fun isSelected(sel: IntArray?, bufferRow: Int, col: Int): Boolean {
        if (sel == null) return false
        val minR = sel[0]
        val minC = sel[1]
        val maxR = sel[2]
        val maxC = sel[3]
        if (bufferRow < minR || bufferRow > maxR) return false
        if (bufferRow == minR && bufferRow == maxR) return col in minC..maxC
        if (bufferRow == minR) return col >= minC
        if (bufferRow == maxR) return col <= maxC
        return true
    }

    private fun isLinkCell(row: TerminalRow, c: Int): Boolean =
        (c < row.isUrlLink.size && row.isUrlLink[c]) || row.hasLinkAt(c)

    private fun cellBackground(row: TerminalRow, c: Int, selected: Boolean): Int {
        if (selected) return selectionBgPaint.color
        if (c < row.isSearchMatch.size && row.isSearchMatch[c]) {
            return if (c < row.isSearchCurrent.size && row.isSearchCurrent[c]) searchCurrentPaint.color else searchMatchPaint.color
        }
        return if ((row.styles[c].toInt() and 4) != 0) row.fgColors[c] else row.bgColors[c]
    }

    private fun cellForeground(row: TerminalRow, c: Int, selected: Boolean): Int {
        if (selected || (c < row.isSearchCurrent.size && row.isSearchCurrent[c])) return Color.BLACK
        return if ((row.styles[c].toInt() and 4) != 0) row.bgColors[c] else row.fgColors[c]
    }

    private fun cellUnderlined(row: TerminalRow, c: Int, selected: Boolean): Boolean =
        (row.styles[c].toInt() and 2) != 0 || (!selected && isLinkCell(row, c))

    private fun drawRowBackground(canvas: Canvas, row: TerminalRow, bufferRow: Int, n: Int, y: Float, sel: IntArray?) {
        var c = 0
        while (c < n) {
            val color = cellBackground(row, c, isSelected(sel, bufferRow, c))
            var end = c + 1
            while (end < n && cellBackground(row, end, isSelected(sel, bufferRow, end)) == color) end++
            if (color != TerminalColor.DEFAULT_BG) {
                bgPaint.color = color
                canvas.drawRect(c * charWidth, y, end * charWidth, y + charHeight, bgPaint)
            }
            c = end
        }
    }

    private fun setTextPaint(color: Int, bold: Boolean, underline: Boolean) {
        textPaint.color = color
        textPaint.isFakeBoldText = bold
        textPaint.isUnderlineText = underline
    }

    private fun drawCombining(canvas: Canvas, row: TerminalRow, col: Int, x: Float, baseline: Float) {
        val text = row.combiningAt(col) ?: return
        canvas.drawText(text, 0, text.length, x, baseline, textPaint)
    }

    private fun drawRowText(canvas: Canvas, row: TerminalRow, bufferRow: Int, n: Int, y: Float, sel: IntArray?) {
        val chars = row.chars
        val baseline = y + charBaseline
        var c = 0
        while (c < n) {
            val ch = chars[c]
            val selected = isSelected(sel, bufferRow, c)

            if (ch == ' ' && (row.styles[c].toInt() and 2) == 0) {
                if (!selected && isLinkCell(row, c)) {
                    canvas.drawLine(c * charWidth, y + charHeight - 3f, (c + 1) * charWidth, y + charHeight - 3f, linkUnderlinePaint)
                }
                c++
                continue
            }
            if (row.hasWide &&
                (ch == TerminalRow.WIDE_TAIL || Character.isLowSurrogate(ch) ||
                    (Character.isHighSurrogate(ch) && !row.isWideHead(c)))
            ) {

                c++
                continue
            }
            val color = cellForeground(row, c, selected)
            val bold = (row.styles[c].toInt() and 1) != 0
            val underline = cellUnderlined(row, c, selected)
            setTextPaint(color, bold, underline)
            if (ch == TerminalRow.ASTRAL) {
                drawAstral(canvas, row.astralAt(c), c * charWidth, y, baseline, color)
                drawCombining(canvas, row, c, c * charWidth, baseline)
                c++
                continue
            }
            if (row.hasWide && row.isWideHead(c)) {
                drawWide(canvas, chars, c, baseline)
                drawCombining(canvas, row, c, c * charWidth, baseline)
                c += 2
                continue
            }
            if (!isFixedPitch || ch.code !in 0x21..0x7e || row.combiningAt(c) != null) {
                canvas.drawText(chars, c, 1, c * charWidth, baseline, textPaint)
                drawCombining(canvas, row, c, c * charWidth, baseline)
                c++
                continue
            }

            var end = c + 1
            var last = c
            while (end < n) {
                val next = chars[end]
                val nextSelected = isSelected(sel, bufferRow, end)
                if (row.combiningAt(end) != null) break
                if (next == ' ') {
                    if (underline || (row.styles[end].toInt() and 2) != 0 || (!nextSelected && isLinkCell(row, end))) break
                } else {
                    if (next.code !in 0x21..0x7e) break
                    if (cellForeground(row, end, nextSelected) != color) break
                    if (((row.styles[end].toInt() and 1) != 0) != bold) break
                    if (cellUnderlined(row, end, nextSelected) != underline) break
                    last = end
                }
                end++
            }
            canvas.drawText(chars, c, last - c + 1, c * charWidth, baseline, textPaint)
            c = last + 1
        }
    }

    private fun drawAstral(canvas: Canvas, cp: Int, x: Float, y: Float, baseline: Float, color: Int) {
        if (Sextants.isSextant(cp)) {
            val mask = Sextants.mask(cp)
            blockPaint.color = color
            val x1 = Math.round(x + charWidth / 2f).toFloat()
            val x2 = x + charWidth
            val y1 = Math.round(y + charHeight / 3f).toFloat()
            val y2 = Math.round(y + charHeight * 2f / 3f).toFloat()
            val y3 = y + charHeight
            for (bit in 0..5) {
                if ((mask and (1 shl bit)) == 0) continue
                val left = if (bit % 2 == 0) x else x1
                val right = if (bit % 2 == 0) x1 else x2
                val top = when (bit / 2) { 0 -> y; 1 -> y1; else -> y2 }
                val bottom = when (bit / 2) { 0 -> y1; 1 -> y2; else -> y3 }
                canvas.drawRect(left, top, right, bottom, blockPaint)
            }
            return
        }
        textPaint.color = color
        val count = Character.toChars(cp, astralChars, 0)
        val width = wideWidths[cp] ?: textPaint.measureText(astralChars, 0, count).also {
            if (wideWidths.size >= 4096) wideWidths.clear()
            wideWidths[cp] = it
        }
        if (width > charWidth + 0.5f) {
            canvas.save()
            canvas.scale(charWidth / width, 1f, x, baseline)
            canvas.drawText(astralChars, 0, count, x, baseline, textPaint)
            canvas.restore()
        } else {
            canvas.drawText(astralChars, 0, count, x, baseline, textPaint)
        }
    }

    private fun drawWide(canvas: Canvas, chars: CharArray, c: Int, baseline: Float) {
        val count = if (Character.isHighSurrogate(chars[c])) 2 else 1
        val key = if (count == 2) (chars[c].code shl 16) or chars[c + 1].code else chars[c].code
        val room = 2 * charWidth
        val width = wideWidths[key] ?: textPaint.measureText(chars, c, count).also {
            if (wideWidths.size >= 4096) wideWidths.clear()
            wideWidths[key] = it
        }
        val x = c * charWidth
        if (width > room + 0.5f) {
            canvas.save()
            canvas.scale(room / width, 1f, x, baseline)
            canvas.drawText(chars, c, count, x, baseline, textPaint)
            canvas.restore()
        } else {
            canvas.drawText(chars, c, count, x, baseline, textPaint)
        }
    }

    private fun drawPinHandle(canvas: Canvas, tipX: Float, tipY: Float, isStart: Boolean, radius: Float) {
        val centerX = if (isStart) tipX - radius * 0.7f else tipX + radius * 0.7f
        val centerY = tipY + radius

        pinHandlePath.reset()
        pinHandlePath.moveTo(tipX, tipY)
        pinHandlePath.lineTo(centerX, centerY - radius * 0.5f)
        pinHandlePath.lineTo(tipX, centerY)
        pinHandlePath.close()

        canvas.drawPath(pinHandlePath, selectionHandlePaint)
        canvas.drawCircle(centerX, centerY, radius, selectionHandlePaint)
        canvas.drawCircle(centerX, centerY, radius, selectionHandleStroke)
    }

    private var downX = 0f
    private var downY = 0f
    private var isEdgeDrag = false

    var onTerminalTouchWhenDrawerOpen: (() -> Boolean)? = null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isSelecting) {
            handleSelectionTouch(event)
            return true
        }

        if (onTerminalTouchWhenDrawerOpen?.invoke() == true) {
            return true
        }

        scaleDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && !touchHadTwoFingers) {

            touchHadTwoFingers = true
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            gestureDetector.onTouchEvent(cancel)
            cancel.recycle()
            parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (touchHadTwoFingers) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                touchHadTwoFingers = false
                isEdgeDrag = false
            }
            return true
        }

        val density = resources.displayMetrics.density
        val edgeSlop = EDGE_SLOP_DP * density

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                scroller.abortAnimation()
                removeCallbacks(flingRunnable)
                downX = event.x
                downY = event.y
                isEdgeDrag = event.x <= edgeSlop
                jumpPillPressed = scrollOffset > 0 && !jumpPillRect.isEmpty && jumpPillRect.contains(event.x, event.y)
                if (jumpPillPressed) invalidate()
                if (isEdgeDrag) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (isEdgeDrag) {
                    val dx = event.x - downX
                    val dy = kotlin.math.abs(event.y - downY)
                    if (dx > 12 * density && dx > dy) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasJumpPill = jumpPillPressed
                if (wasJumpPill) {
                    jumpPillPressed = false
                    invalidate()
                }
                val wasEdgeDrag = isEdgeDrag
                isEdgeDrag = false
                val dx = kotlin.math.abs(event.x - downX)
                val dy = kotlin.math.abs(event.y - downY)
                val slop = 24 * density
                if (!wasEdgeDrag && !wasJumpPill && dx < slop && dy < slop) {
                    requestFocus()
                    showKeyboard()
                }
            }
        }

        gestureDetector.onTouchEvent(event)
        return true
    }

    private fun handleSelectionTouch(event: MotionEvent) {
        val density = resources.displayMetrics.density
        val touchTolerance = 40f * density
        val radius = 13f * density

        val norm = getNormalizedSelection()
        val minR = norm[0]
        val minC = norm[1]
        val maxR = norm[2]
        val maxC = norm[3]

        val startScreenR = minR + scrollOffset
        val endScreenR = maxR + scrollOffset

        val startHandleX = minC * charWidth - radius * 0.7f
        val startHandleY = (startScreenR + 1) * charHeight + radius

        val endHandleX = (maxC + 1) * charWidth + radius * 0.7f
        val endHandleY = (endScreenR + 1) * charHeight + radius

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                val distStart = hypot(event.x - startHandleX, event.y - startHandleY)
                val distEnd = hypot(event.x - endHandleX, event.y - endHandleY)

                activeHandle = if (distStart < touchTolerance) {
                    ActiveHandle.START
                } else if (distEnd < touchTolerance) {
                    ActiveHandle.END
                } else {
                    ActiveHandle.NONE
                }

                selectionAutoScrollDirection = 0
                removeCallbacks(selectionAutoScrollRunnable)
                lastSelectionTouchX = event.x
                lastSelectionTouchY = event.y

                if (activeHandle == ActiveHandle.NONE) {

                    clearSelection()
                    requestFocus()
                    showKeyboard()
                } else {
                    hideActionPopup()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                lastSelectionTouchX = event.x
                lastSelectionTouchY = event.y
                if (activeHandle == ActiveHandle.START) {
                    selectStartRow = screenYToBufferRow(event.y)
                    selectStartCol = screenXToCol(event.x)
                    invalidate()
                } else if (activeHandle == ActiveHandle.END) {
                    selectEndRow = screenYToBufferRow(event.y)
                    selectEndCol = screenXToCol(event.x)
                    invalidate()
                }

                if (activeHandle != ActiveHandle.NONE) {
                    val edgeZone = charHeight * 2.5f
                    if (event.y <= edgeZone && scrollOffset < historySize) {
                        if (selectionAutoScrollDirection != 1) {
                            selectionAutoScrollDirection = 1
                            removeCallbacks(selectionAutoScrollRunnable)
                            post(selectionAutoScrollRunnable)
                        }
                    } else if (event.y >= height - edgeZone && scrollOffset > 0) {
                        if (selectionAutoScrollDirection != -1) {
                            selectionAutoScrollDirection = -1
                            removeCallbacks(selectionAutoScrollRunnable)
                            post(selectionAutoScrollRunnable)
                        }
                    } else {
                        if (selectionAutoScrollDirection != 0) {
                            selectionAutoScrollDirection = 0
                            removeCallbacks(selectionAutoScrollRunnable)
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                selectionAutoScrollDirection = 0
                removeCallbacks(selectionAutoScrollRunnable)
                activeHandle = ActiveHandle.NONE
                if (isSelecting) {
                    showActionPopup()
                }
            }
        }
    }

    private fun screenYToBufferRow(y: Float): Int {
        val screenRow = (y / charHeight).toInt().coerceIn(0, rows - 1)
        return screenRow - scrollOffset
    }

    private fun screenXToCol(x: Float): Int {
        return (x / charWidth).toInt().coerceIn(0, cols - 1)
    }

    private fun reconcileSelectionHistory() {
        if (!isSelecting) {
            selectionHistoryAnchor = historySize
            return
        }
        val current = historySize
        val delta = selectionHistoryAnchor - current
        if (delta != 0) {
            selectStartRow += delta
            selectEndRow += delta
            selectionHistoryAnchor = current
        }
    }

    private fun getNormalizedSelection(): IntArray {
        reconcileSelectionHistory()
        return if (selectStartRow < selectEndRow || (selectStartRow == selectEndRow && selectStartCol <= selectEndCol)) {
            intArrayOf(selectStartRow, selectStartCol, selectEndRow, selectEndCol)
        } else {
            intArrayOf(selectEndRow, selectEndCol, selectStartRow, selectStartCol)
        }
    }

    private fun startSelectionAt(x: Float, y: Float) {
        val emulator = session?.emulator ?: return
        val buffer = emulator.buffer
        val bufferRow = screenYToBufferRow(y)
        val col = screenXToCol(x)

        var startC = col
        var endC = col

        emulator.lock.withLock {
            val row = buffer.rowForIndex(bufferRow)

            if (row != null && col in 0 until row.cols) {
                val isWordChar = { c: Char ->
                    c.isLetterOrDigit() || c == '_' || c == '-' || c == '/' || c == '.' ||
                        c == TerminalRow.WIDE_TAIL || Character.isSurrogate(c)
                }
                val clickedChar = row.chars[col]

                if (isWordChar(clickedChar)) {
                    while (startC > 0 && isWordChar(row.chars[startC - 1])) {
                        startC--
                    }
                    while (endC < row.cols - 1 && isWordChar(row.chars[endC + 1])) {
                        endC++
                    }
                } else if (clickedChar != ' ') {
                    while (startC > 0 && row.chars[startC - 1] != ' ') {
                        startC--
                    }
                    while (endC < row.cols - 1 && row.chars[endC + 1] != ' ') {
                        endC++
                    }
                }

                if (row.hasWide) {
                    if (row.isTail(startC)) startC--
                    if (row.isWideHead(endC)) endC++
                }
            }
        }

        selectStartRow = bufferRow
        selectStartCol = startC
        selectEndRow = bufferRow
        selectEndCol = endC
        isSelecting = true
        invalidate()
        post {
            showActionPopup()
        }
    }

    private fun showActionPopup() {
        if (!isSelecting || !isAttachedToWindow) return
        hideActionPopup()

        val p = Chrome.palette
        val density = resources.displayMetrics.density
        val hairline = density.toInt().coerceAtLeast(1)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = (4 * density).toInt()
            setPadding(pad, pad, pad, pad)
            background = Chrome.rounded(p.raised, 8 * density, p.outline, hairline)
        }

        fun divider() = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(hairline, (24 * density).toInt())
            setBackgroundColor(p.outline)
        }

        val createButton = { label: Int, onClick: () -> Unit ->
            TextView(context).apply {
                setText(label)
                setTextColor(p.textDim)
                textSize = 14f
                typeface = Typeface.DEFAULT
                val hPad = (16 * density).toInt()
                val vPad = (12 * density).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                minWidth = (64 * density).toInt()
                minHeight = (48 * density).toInt()
                minimumHeight = (48 * density).toInt()
                background = Chrome.flatPressable(p.raised, p.raisedHigh)
                setOnClickListener { onClick() }
            }
        }

        layout.addView(createButton(R.string.action_copy) { copySelectionToClipboard() })
        layout.addView(divider())
        layout.addView(createButton(R.string.action_paste) { pasteFromClipboard() })
        layout.addView(divider())
        layout.addView(createButton(R.string.action_select_all) { selectAllText() })

        val popup = PopupWindow(layout, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
            isOutsideTouchable = false
            elevation = 0f
        }
        actionPopup = popup

        layout.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val origin = IntArray(2)
        getLocationOnScreen(origin)
        val norm = getNormalizedSelection()
        val pos = actionPopupPosition(
            viewLeft = origin[0], viewTop = origin[1], viewWidth = width, viewHeight = height,
            popupWidth = layout.measuredWidth, popupHeight = layout.measuredHeight,
            selectionLeft = (norm[1] * charWidth).toInt(),
            selectionTop = ((norm[0] + scrollOffset).coerceIn(0, rows - 1) * charHeight).toInt(),
            selectionBottom = ((norm[2] + scrollOffset + 1).coerceIn(1, rows) * charHeight).toInt(),
            gap = (8 * density).toInt(),
            handles = (13 * density * 2.6f).toInt()
        )
        popup.showAtLocation(this, Gravity.NO_GRAVITY, pos[0], pos[1])
    }

    fun hideActionPopup() {
        actionPopup?.dismiss()
        actionPopup = null
    }

    fun clearSelection() {
        if (isSelecting) {
            isSelecting = false
            selectionAutoScrollDirection = 0
            removeCallbacks(selectionAutoScrollRunnable)
            activeHandle = ActiveHandle.NONE
            hideActionPopup()
            invalidate()
        }
    }

    fun sanitizePastedText(raw: String): String {

        var s = raw.trimEnd('\r', '\n')
        if (s.isEmpty()) return ""

        s = s.replace(Regex("\\\\[\\r\\n]+\\s*"), " ")

        s = s.replace(Regex("[\\r\\n]+"), " ")
        return s
    }

    fun copySelectionToClipboard(): Boolean {

        if (!isSelecting) return false
        val text = selectedTerminalText()
        if (text != null) {
            putOnClipboard(text)
        } else {
            Toast.makeText(context, R.string.select_text_first, Toast.LENGTH_SHORT).show()
        }
        clearSelection()
        return text != null
    }

    private fun cutSelectionToClipboard(): Boolean {
        val text = selectedTerminalText()
        if (text != null) putOnClipboard(text)
        deleteSelection()
        return text != null
    }

    private fun putOnClipboard(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("Miauterm", text))
        Toast.makeText(context, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
    }

    fun pasteFromClipboard(plainTextOnly: Boolean = false) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = clipboard.primaryClip ?: return
        if (clip.itemCount == 0) return
        val item = clip.getItemAt(0)

        val uri = item.uri
        val mimeType = if (uri != null) {
            try { context.contentResolver.getType(uri) } catch (e: Exception) { null }
        } else null
        val hasImageMime = clip.description.hasMimeType("image/*") ||
            (mimeType != null && mimeType.startsWith("image/")) ||
            (uri != null && uri.path?.let { p ->
                p.endsWith(".png", true) || p.endsWith(".jpg", true) || p.endsWith(".jpeg", true) ||
                p.endsWith(".webp", true) || p.endsWith(".gif", true)
            } == true)

        val preferText = plainTextOnly && !item.text.isNullOrEmpty()
        if (!preferText && uri != null && hasImageMime) {
            val target = session
            saveImageFromUriAsync(uri, mimeType) { savedPath ->
                if (savedPath != null) {
                    target?.write(savedPath)
                    scrollOffset = 0
                    invalidate()
                    clearSelection()
                    Toast.makeText(context, context.getString(R.string.pasted_image_path, savedPath), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, R.string.image_save_failed, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        val rawText = item?.coerceToText(context)?.toString() ?: return
        val text = pastedText(rawText)
        if (text.isNotEmpty()) {
            session?.write(text)
            scrollOffset = 0
            invalidate()
        }
        clearSelection()
    }

    private fun pastedText(raw: String): String {
        return session?.emulator?.bracketedPaste(raw) ?: sanitizePastedText(raw)
    }

    private var clipboardExecutor: java.util.concurrent.ExecutorService? = null

    private fun clipboardExecutor(): java.util.concurrent.ExecutorService {
        val existing = clipboardExecutor
        if (existing != null && !existing.isShutdown) return existing
        val created = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Miauterm-ClipboardImage").apply { isDaemon = true }
        }
        clipboardExecutor = created
        return created
    }

    private fun saveImageFromUriAsync(
        uri: Uri,
        mimeType: String?,
        onResult: (String?) -> Unit
    ) {
        clipboardExecutor().execute {
            val path = runCatching { saveImageFromUri(uri, mimeType) }.getOrNull()
            post { onResult(path) }
        }
    }

    private fun pruneClipboardImages(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        val cutoff = System.currentTimeMillis() - 86_400_000L
        val remaining = ArrayList<File>(files.size)
        for (f in files) {
            if (f.lastModified() < cutoff) {
                try { f.delete() } catch (_: Exception) {}
            } else {
                remaining.add(f)
            }
        }
        if (remaining.size > 32) {
            remaining.sortBy { it.lastModified() }
            val toRemove = remaining.size - 32
            for (i in 0 until toRemove) {
                try { remaining[i].delete() } catch (_: Exception) {}
            }
        }
    }

    private fun saveImageFromUri(uri: Uri, mimeType: String?): String? {
        try {
            if (uri.scheme == "file" && uri.path != null) {
                val path = uri.path
                if (path != null) {
                    val f = File(path)
                    if (f.exists()) return f.absolutePath + " "
                }
            }

            val ext = when (mimeType?.lowercase()) {
                "image/jpeg", "image/jpg" -> ".jpg"
                "image/gif" -> ".gif"
                "image/webp" -> ".webp"
                "image/svg+xml" -> ".svg"
                else -> ".png"
            }

            val destDir = File(context.filesDir, "clipboard_images").apply {
                if (!exists()) {
                    mkdirs()
                }
                setReadable(false, false)
                setReadable(true, true)
                setWritable(false, false)
                setWritable(true, true)
                setExecutable(false, false)
                setExecutable(true, true)
                try { Os.chmod(absolutePath, 448) } catch (_: Exception) {}
            }

            pruneClipboardImages(destDir)

            val timeStamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.US).format(java.util.Date())
            val uniqueSuffix = System.nanoTime() and 0xFFFF
            val targetFile = File(destDir, "miauterm_img_${timeStamp}_${uniqueSuffix}${ext}")
            if (!targetFile.exists()) {
                targetFile.createNewFile()
            }
            targetFile.setReadable(false, false)
            targetFile.setReadable(true, true)
            targetFile.setWritable(false, false)
            targetFile.setWritable(true, true)
            try { Os.chmod(targetFile.absolutePath, 384) } catch (_: Exception) {}

            val copied = context.contentResolver.openInputStream(uri)?.use { inStream ->
                targetFile.outputStream().use { outStream ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    var completed = true
                    while (true) {
                        val count = inStream.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_CLIPBOARD_IMAGE_BYTES) {
                            completed = false
                            break
                        }
                        outStream.write(buffer, 0, count)
                    }
                    completed
                }
            } ?: false
            if (!copied) {
                try { targetFile.delete() } catch (_: Exception) {}
                return null
            }

            targetFile.setReadable(false, false)
            targetFile.setReadable(true, true)
            targetFile.setWritable(false, false)
            targetFile.setWritable(true, true)
            try { Os.chmod(targetFile.absolutePath, 384) } catch (_: Exception) {}
            return targetFile.absolutePath + " "
        } catch (e: Exception) {
            android.util.Log.e("TerminalView", "Failed to save clipboard image", e)
            return null
        }
    }

    fun selectAllText() {
        val histSize = session?.emulator?.buffer?.history?.size ?: 0
        isSelecting = true
        selectStartRow = -histSize
        selectStartCol = 0
        selectEndRow = rows - 1
        selectEndCol = cols - 1
        invalidate()
        post {
            showActionPopup()
        }
    }

    private fun selectedTerminalText(): String? {
        if (!isSelecting) return null
        val norm = getNormalizedSelection()
        val emulator = session?.emulator ?: return null

        val text = emulator.lock.withLock {
            emulator.buffer.getSelectedText(norm[0], norm[1], norm[2], norm[3])
        }
        return text.takeIf { it.isNotEmpty() }
    }

    private fun deleteSelection(): Boolean {
        if (!isSelecting) return false
        val emulator = session?.emulator
        var sequence = ""
        if (emulator != null) {
            emulator.lock.withLock {
                val buffer = emulator.buffer
                val norm = getNormalizedSelection()
                if (!buffer.isAlternate && norm[0] == norm[2] && norm[0] == buffer.cursorRow) {
                    val count = norm[3] - norm[1] + 1
                    sequence = when {
                        norm[3] == buffer.cursorCol -> "\u007f".repeat(count)
                        norm[3] < buffer.cursorCol ->
                            "\u001b[D".repeat(buffer.cursorCol - norm[3]) + "\u007f".repeat(count)
                        norm[1] > buffer.cursorCol ->
                            "\u001b[3~".repeat(norm[1] - buffer.cursorCol + count)
                        else -> "\u007f".repeat((buffer.cursorCol - norm[1]).coerceAtLeast(0))
                    }
                }
            }
        }
        clearSelection()
        if (sequence.isNotEmpty()) {
            scrollOffset = 0
            session?.write(sequence)
        }
        return sequence.isNotEmpty()
    }

    private fun postSearchChanged() {
        val listener = onSearchChanged ?: return
        val q = searchQuery
        val i = searchIndex
        val t = searchHits.size
        post { try { listener.invoke(q, i, t) } catch (_: Exception) {} }
    }

    fun startSearch(query: String) {
        searchQuery = query
        searchIndex = -1
        searchScanGeneration.incrementAndGet()
        if (query.isEmpty()) {
            searchHits = emptyList()
            session?.emulator?.let { emulator -> emulator.lock.withLock { emulator.buffer.clearSearchHighlights() } }
            postSearchChanged()
            postInvalidate()
            return
        }
        queueSearchScan(resetToLatest = true)
    }

    private fun refreshSearchHighlights() = queueSearchScan(resetToLatest = false)

    private fun queueSearchScan(resetToLatest: Boolean) {
        val emulator = session?.emulator ?: return
        val query = searchQuery
        if (query.isEmpty()) return
        val generation = searchScanGeneration.incrementAndGet()
        if (!searchScanPending.compareAndSet(false, true)) return
        searchScanOwner.set(generation)
        val sessionAtRequest = session
        try {
            scanExecutor().execute {
                val hits = try {
                    emulator.lock.withLock { TerminalSearch.findAll(emulator.buffer, query, ignoreCase = true) }
                } catch (_: Exception) {
                    emptyList()
                }
                val posted = post {
                    if (searchScanOwner.get() != generation) return@post
                    searchScanPending.set(false)
                    if (generation != searchScanGeneration.get() || session !== sessionAtRequest || searchQuery != query) {
                        if (isAttachedToWindow && searchQuery.isNotEmpty()) {
                            queueSearchScan(resetToLatest = resetToLatest || searchQuery != query)
                        }
                        return@post
                    }
                    val priorAnchor = searchHits.getOrNull(searchIndex)?.let { it.row to it.startCol }
                    val priorIndex = searchIndex
                    val anchorIndex = priorAnchor?.let { old ->
                        hits.indexOfFirst { it.row == old.first && it.startCol == old.second }.takeIf { it >= 0 }
                    }
                    searchHits = hits
                    searchIndex = when {
                        hits.isEmpty() -> -1
                        resetToLatest -> hits.lastIndex
                        anchorIndex != null -> anchorIndex
                        else -> priorIndex.coerceIn(0, hits.lastIndex)
                    }
                    emulator.lock.withLock {
                        emulator.buffer.markSearchHits(hits, searchIndex)
                        if (resetToLatest || (priorAnchor != null && anchorIndex == null)) {
                            hits.getOrNull(searchIndex)?.let(::scrollToSearchHit)
                        }
                    }
                    postSearchChanged()
                    postInvalidate()
                }
                if (!posted && searchScanOwner.compareAndSet(generation, 0)) searchScanPending.set(false)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            if (searchScanOwner.compareAndSet(generation, 0)) searchScanPending.set(false)
        }
    }

    fun nextSearchHit() {
        if (searchHits.isEmpty()) return
        val emulator = session?.emulator ?: return
        searchIndex = (searchIndex + 1) % searchHits.size
        emulator.lock.withLock {
            emulator.buffer.markSearchHits(searchHits, searchIndex)
            scrollToSearchHit(searchHits[searchIndex])
        }
        postSearchChanged()
        postInvalidate()
    }

    fun prevSearchHit() {
        if (searchHits.isEmpty()) return
        val emulator = session?.emulator ?: return
        searchIndex = if (searchIndex - 1 < 0) searchHits.size - 1 else searchIndex - 1
        emulator.lock.withLock {
            emulator.buffer.markSearchHits(searchHits, searchIndex)
            scrollToSearchHit(searchHits[searchIndex])
        }
        postSearchChanged()
        postInvalidate()
    }

    fun clearSearch() {
        searchHits = emptyList()
        searchIndex = -1
        searchQuery = ""
        try {
            val emulator = session?.emulator ?: return
            emulator.lock.withLock { emulator.buffer.clearSearchHighlights() }
        } finally {
            postSearchChanged()
            postInvalidate()
        }
    }

    private fun scrollToSearchHit(hit: TerminalBuffer.SearchHit) {
        val buffer = session?.emulator?.buffer ?: return
        val maxOffset = buffer.history.size
        val alreadyVisible = scrollOffset >= -hit.row && scrollOffset <= (rows - 1 - hit.row)
        if (alreadyVisible) return
        val desired = (rows / 2) - hit.row
        scrollOffset = desired.coerceIn(0, maxOffset)
    }

    fun refreshUrlLinks() {
        val emulator = session?.emulator ?: return
        val generation = urlScanGeneration.incrementAndGet()
        if (!urlScanPending.compareAndSet(false, true)) return
        urlScanOwner.set(generation)
        val sessionAtRequest = session
        try {
            scanExecutor().execute {
                val urls = try {
                    emulator.lock.withLock { TerminalSearch.findUrls(emulator.buffer) }
                } catch (_: Exception) {
                    emptyList()
                }
                val posted = post {
                    if (urlScanOwner.get() != generation) return@post
                    urlScanPending.set(false)
                    if (generation != urlScanGeneration.get() || session !== sessionAtRequest) {
                        if (isAttachedToWindow && session != null) refreshUrlLinks()
                        return@post
                    }
                    emulator.lock.withLock {
                        urlHits = urls
                        emulator.buffer.clearUrlHighlights()
                        for (url in urls) {
                            val row = url.rowRef ?: emulator.buffer.rowForIndex(url.row) ?: continue
                            for (col in url.startCol..url.endCol) {
                                if (col in 0 until row.cols) row.isUrlLink[col] = true
                            }
                            row.hasUrlFlags = true
                        }
                    }
                    postInvalidate()
                }
                if (!posted && urlScanOwner.compareAndSet(generation, 0)) urlScanPending.set(false)
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            if (urlScanOwner.compareAndSet(generation, 0)) urlScanPending.set(false)
        }
    }

    private fun handleUrlTap(x: Float, y: Float): Boolean {
        val screenRow = (y / charHeight).toInt()
        if (screenRow !in 0 until rows) return false
        val col = (x / charWidth).toInt()
        if (col !in 0 until cols) return false
        val bufferRow = screenRow - scrollOffset

        val emulator = session?.emulator
        if (emulator != null) {
            val target = emulator.lock.withLock { emulator.buffer.rowForIndex(bufferRow)?.linkAt(col) }
            if (target != null) {
                onUrlTapped?.invoke(target)
                return true
            }
        }

        if (urlHits.isEmpty()) return false
        for (u in urlHits) {
            if (u.row == bufferRow && col in u.startCol..u.endCol) {
                val url = TerminalSearch.normalizeUrl(u.url)
                onUrlTapped?.invoke(url)
                return true
            }
        }
        return false
    }

    fun showKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        post {
            imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    @Suppress("DEPRECATION")
    fun toggleKeyboard() {
        requestFocus()
        val controller = ViewCompat.getWindowInsetsController(this) ?: return
        val ime = WindowInsetsCompat.Type.ime()
        val isImeVisible = ViewCompat.getRootWindowInsets(this)?.isVisible(ime) == true
        if (isImeVisible) controller.hide(ime) else controller.show(ime)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    @Suppress("DEPRECATION")
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
        outAttrs.privateImeOptions = "nm"

        val mimeTypes = arrayOf(
            "image/png",
            "image/jpeg",
            "image/jpg",
            "image/gif",
            "image/webp",
            "image/*"
        )
        EditorInfoCompat.setContentMimeTypes(outAttrs, mimeTypes)

        outAttrs.initialSelStart = IME_LINE.length
        outAttrs.initialSelEnd = IME_LINE.length

        val baseConnection = object : BaseInputConnection(this, false) {
            private var composingLength = 0
            private var composingText: String? = null
            private var batchDepth = 0
            private var linePending = false

            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = IME_LINE.takeLast(n.coerceAtLeast(0))

            override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""

            override fun getSelectedText(flags: Int): CharSequence? = selectedTerminalText()

            override fun performContextMenuAction(id: Int): Boolean = when (id) {
                android.R.id.selectAll -> {
                    selectAllText()
                    true
                }
                android.R.id.copy -> copySelectionToClipboard()
                android.R.id.cut -> cutSelectionToClipboard()
                android.R.id.paste -> {
                    pasteFromClipboard()
                    true
                }
                android.R.id.pasteAsPlainText -> {
                    pasteFromClipboard(plainTextOnly = true)
                    true
                }
                else -> super.performContextMenuAction(id)
            }

            @RequiresApi(Build.VERSION_CODES.S)
            override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText {
                val before = IME_LINE.takeLast(beforeLength.coerceAtLeast(0))
                return SurroundingText(before, before.length, before.length, IME_LINE.length - before.length)
            }

            override fun beginBatchEdit(): Boolean {
                batchDepth++
                return true
            }

            override fun endBatchEdit(): Boolean {
                if (batchDepth > 0) batchDepth--
                if (batchDepth == 0 && linePending) {
                    linePending = false
                    reportLine()
                }
                return batchDepth > 0
            }

            private fun lineIsBack() {
                if (batchDepth > 0) {
                    linePending = true
                } else {
                    reportLine()
                }
            }

            private fun reportLine() {
                if (composingLength != 0) return
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
                imm.updateSelection(this@TerminalView, IME_LINE.length, IME_LINE.length, -1, -1)
            }

            private fun sendCharacters(str: String) {
                var i = 0
                while (i < str.length) {
                    val c = str[i]
                    if (Character.isHighSurrogate(c) && i + 1 < str.length && Character.isLowSurrogate(str[i + 1])) {
                        sendText(str.substring(i, i + 2))
                        i += 2
                        continue
                    }
                    if (c == '\n' || c == '\r') sendKeySequence(KeyEvent.KEYCODE_ENTER) else sendChar(c)
                    i++
                }
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val value = text?.toString().orEmpty()

                if (composingLength > 0 && value == composingText) {
                    composingLength = 0
                    composingText = null
                    lineIsBack()
                    return true
                }

                if (value.isEmpty() && composingLength == 0 && deleteSelection()) {
                    lineIsBack()
                    return true
                }
                clearSelection()

                for (i in 0 until composingLength) {
                    sendKeySequence(KeyEvent.KEYCODE_DEL)
                }
                composingLength = 0
                composingText = null
                if (value.isNotEmpty()) {
                    if (value == "\n" || value == "\r" || value == "\r\n") {
                        sendKeySequence(KeyEvent.KEYCODE_ENTER)
                        return true
                    }

                    if (value.length > 1 && session?.emulator?.isBracketedPasteMode == true &&
                        value.any { it == '\n' || it == '\r' }
                    ) {
                        val paste = pastedText(value)
                        if (paste.isNotEmpty()) {
                            scrollOffset = 0
                            session?.write(paste)
                        }
                        return true
                    }
                    val str = if (value.length > 1) sanitizePastedText(value) else value
                    sendCharacters(str)
                }
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                clearSelection()
                val str = text?.toString() ?: ""
                for (i in 0 until composingLength) {
                    sendKeySequence(KeyEvent.KEYCODE_DEL)
                }
                composingLength = 0
                composingText = null
                if (str.isNotEmpty()) {
                    sendCharacters(str)
                    composingLength = str.codePointCount(0, str.length)
                    composingText = str
                }
                return true
            }

            override fun setComposingRegion(start: Int, end: Int): Boolean = true

            override fun finishComposingText(): Boolean = true

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (deleteSelection()) {
                    composingLength = 0
                    composingText = null
                    lineIsBack()
                    return true
                }
                val before = beforeLength.coerceAtLeast(0)
                if (before > 0 && composingLength > 0) {
                    val remove = minOf(before, composingLength)
                    for (i in 0 until remove) {
                        sendKeySequence(KeyEvent.KEYCODE_DEL)
                    }
                    composingLength -= remove
                    composingText = if (composingLength == 0) null else composingText?.let { current ->
                        val drop = current.codePointCount(0, current.length) - composingLength
                        var offset = 0
                        var dropped = 0
                        while (offset < current.length && dropped < drop) {
                            offset += Character.charCount(current.codePointAt(offset))
                            dropped++
                        }
                        current.substring(offset)
                    }
                    lineIsBack()
                    return true
                }
                if (before == 0 && afterLength == 0) {
                    sendKeySequence(KeyEvent.KEYCODE_DEL)
                } else {
                    for (i in 0 until before) {
                        sendKeySequence(KeyEvent.KEYCODE_DEL)
                    }
                }
                lineIsBack()
                return true
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                deleteSurroundingText(beforeLength, afterLength)

            override fun performEditorAction(actionCode: Int): Boolean {
                clearSelection()
                sendKeySequence(KeyEvent.KEYCODE_ENTER)
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val handled = onKeyDown(event.keyCode, event)
                    if (event.keyCode == KeyEvent.KEYCODE_DEL || event.keyCode == KeyEvent.KEYCODE_FORWARD_DEL) lineIsBack()
                    return handled
                }
                return true
            }
        }

        val callback = InputConnectionCompat.OnCommitContentListener { inputContentInfo, flags, _ ->
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1 &&
                    (flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0) {
                    try {
                        inputContentInfo.requestPermission()
                    } catch (e: Exception) {
                        android.util.Log.e("TerminalView", "Failed to request permission for content info", e)
                        return@OnCommitContentListener false
                    }
                }

                val uri = inputContentInfo.contentUri
                val description = inputContentInfo.description
                val mimeType = if (description.mimeTypeCount > 0) description.getMimeType(0) else null
                val target = session
                val releasePermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1 &&
                    (flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0

                saveImageFromUriAsync(uri, mimeType) { savedPath ->
                    try {
                        if (savedPath != null) {
                            target?.write(savedPath)
                            scrollOffset = 0
                            invalidate()
                            clearSelection()
                            Toast.makeText(context, context.getString(R.string.pasted_image_path, savedPath), Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, R.string.image_save_failed, Toast.LENGTH_SHORT).show()
                        }
                    } finally {
                        if (releasePermission) {
                            try {
                                inputContentInfo.releasePermission()
                            } catch (e: Exception) {}
                        }
                    }
                }
                true
            } catch (e: Exception) {
                android.util.Log.e("TerminalView", "Error committing rich content", e)
                false
            }
        }

        return InputConnectionCompat.createWrapper(baseConnection, outAttrs, callback)
    }

    fun sendChar(ch: Char) {
        val sess = session ?: return
        if (!sess.isRunning) {
            if (ch == '\n' || ch == '\r') {
                sess.onCloseRequested?.invoke()
            }
            return
        }
        clearSelection()
        scrollOffset = 0
        val baseChar = if (ch == '\n') '\r' else ch
        val targetChar = if (isShiftPressed && baseChar.isLetter()) baseChar.uppercaseChar() else baseChar
        val bytes = KeyMapper.getCharBytes(targetChar, isCtrlPressed, isAltPressed)
        sess.write(bytes)
        restartCursorBlink()
        isCtrlPressed = false
        isAltPressed = false
        isShiftPressed = false
    }

    fun sendText(text: String) {
        val sess = session ?: return
        if (!sess.isRunning) return
        clearSelection()
        scrollOffset = 0
        val payload = if (isShiftPressed) text.map { if (it.isLetter()) it.uppercaseChar() else it }.joinToString("") else text
        sess.write(KeyMapper.getTextBytes(payload, isCtrlPressed, isAltPressed))
        restartCursorBlink()
        isCtrlPressed = false
        isAltPressed = false
        isShiftPressed = false
    }

    fun sendKeySequence(keyCode: Int, shiftPressed: Boolean = false): Boolean {
        val sess = session ?: return false
        if (!sess.isRunning) {
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                sess.onCloseRequested?.invoke()
                return true
            }
            return false
        }
        clearSelection()
        scrollOffset = 0
        val useShift = isShiftPressed || shiftPressed
        val isAppCursor = sess.emulator.isApplicationCursorKeys
        val bytes = KeyMapper.getEscapeSequence(keyCode, isCtrlPressed, isAltPressed, isAppCursor, useShift)
        return if (bytes != null) {
            sess.write(bytes)
            restartCursorBlink()
            isCtrlPressed = false
            isAltPressed = false
            isShiftPressed = false
            true
        } else {
            false
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {

        when (clipboardShortcut(keyCode, event.isCtrlPressed, event.isShiftPressed, event.isAltPressed)) {
            ClipboardShortcut.PASTE -> {
                if (event.repeatCount == 0) pasteFromClipboard()
                return true
            }
            ClipboardShortcut.COPY -> if (isSelecting || event.repeatCount > 0) {
                if (event.repeatCount == 0) copySelectionToClipboard()
                return true
            }
            null -> {}
        }

        when (keyCode) {
            KeyEvent.KEYCODE_PASTE -> {
                pasteFromClipboard()
                return true
            }
            KeyEvent.KEYCODE_COPY -> {
                copySelectionToClipboard()
                return true
            }
            KeyEvent.KEYCODE_CUT -> {
                cutSelectionToClipboard()
                return true
            }
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> if (deleteSelection()) return true
        }
        clearSelection()
        scrollOffset = 0
        if (sendKeySequence(keyCode, event.isShiftPressed)) {
            return true
        }

        val unicode = event.getUnicodeChar(event.metaState)
        if (unicode > 0) {
            sendChar(unicode.toChar())
            return true
        }

        return super.onKeyDown(keyCode, event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.EditText"
        info.isFocusable = true
        info.isFocused = isFocused
        info.isScrollable = true

        val emulator = session?.emulator
        if (emulator != null) {
            info.text = accessibilityText
            info.contentDescription = context.getString(R.string.terminal_screen_desc, cols, rows)
        } else {
            info.contentDescription = context.getString(R.string.terminal_screen_inactive_desc)
        }
    }
}

private const val IME_LINE = " "

internal fun selectionBackground(dark: Boolean, background: Int, accent: Int): Int =
    if (dark) Chrome.WHITE else Chrome.mix(background, accent, 0.35f)


internal enum class ClipboardShortcut { PASTE, COPY }

internal fun clipboardShortcut(keyCode: Int, ctrl: Boolean, shift: Boolean, alt: Boolean): ClipboardShortcut? = when {
    keyCode == KeyEvent.KEYCODE_V && ctrl && (shift || alt) -> ClipboardShortcut.PASTE
    keyCode == KeyEvent.KEYCODE_INSERT && shift && !ctrl && !alt -> ClipboardShortcut.PASTE
    keyCode == KeyEvent.KEYCODE_C && ctrl && shift && !alt -> ClipboardShortcut.COPY
    keyCode == KeyEvent.KEYCODE_INSERT && ctrl && !shift && !alt -> ClipboardShortcut.COPY
    else -> null
}

internal fun selectionHoldsCell(norm: IntArray, row: Int, col: Int): Boolean =
    (row > norm[0] || (row == norm[0] && col >= norm[1])) &&
        (row < norm[2] || (row == norm[2] && col <= norm[3]))

internal const val MIN_PINCH_TEXT_SP = 6f
internal const val MAX_PINCH_TEXT_SP = 36f

internal fun pinchTextSize(startSp: Float, scale: Float): Float =
    Math.round(startSp * scale).toFloat().coerceIn(MIN_PINCH_TEXT_SP, MAX_PINCH_TEXT_SP)

internal fun actionPopupPosition(
    viewLeft: Int, viewTop: Int, viewWidth: Int, viewHeight: Int,
    popupWidth: Int, popupHeight: Int,
    selectionLeft: Int, selectionTop: Int, selectionBottom: Int,
    gap: Int, handles: Int
): IntArray {
    val above = selectionTop - gap - popupHeight
    val y = if (above >= 0) above else (selectionBottom + handles).coerceAtMost(viewHeight - popupHeight)
    val x = selectionLeft.coerceAtMost(viewWidth - popupWidth)
    return intArrayOf(viewLeft + x.coerceAtLeast(0), viewTop + y.coerceAtLeast(0))
}
