package salu.Kandoraq.miauterm.view

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import salu.Kandoraq.Miauterm.R

class SessionTabsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    class Tab(val title: String)

    var onSelect: ((Int) -> Unit)? = null
    var onClose: ((Int) -> Unit)? = null
    var onNew: (() -> Unit)? = null
    var onRename: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val scroll = HorizontalScrollView(context)
    private val strip = LinearLayout(context)
    private val newButton = ImageView(context)
    private var tabs: List<Tab> = emptyList()
    private var active = -1
    private var canAddSessions = true

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL

        scroll.isHorizontalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        strip.orientation = HORIZONTAL
        strip.gravity = Gravity.CENTER_VERTICAL
        strip.setPadding(dp(8), 0, dp(4), 0)
        scroll.addView(strip, android.widget.FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(scroll, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

        newButton.setImageResource(R.drawable.ic_add)
        newButton.isFocusable = true
        newButton.isClickable = true
        newButton.background = Chrome.flatPressable(Chrome.palette.bar, Chrome.palette.raisedHigh)
        newButton.scaleType = ImageView.ScaleType.FIT_CENTER
        newButton.setPadding(dp(12), dp(12), dp(12), dp(12))
        newButton.contentDescription = context.getString(R.string.drawer_new_session)
        newButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onNew?.invoke()
        }
        addView(newButton, LayoutParams(dp(40), LayoutParams.MATCH_PARENT))
        applyPalette()
    }

    fun update(newTabs: List<Tab>, activeIndex: Int, canAdd: Boolean = true) {
        val unchanged = activeIndex == active && newTabs.size == tabs.size &&
            canAdd == canAddSessions && newTabs.indices.all { newTabs[it].title == tabs[it].title }
        tabs = newTabs
        canAddSessions = canAdd
        val activeChanged = activeIndex != active
        active = activeIndex
        if (unchanged) return
        newButton.visibility = if (canAddSessions) View.VISIBLE else View.GONE
        rebuild()
        if (activeChanged) scrollToActive()
    }

    fun applyPalette() {
        val p = Chrome.palette
        val scrollX = scroll.scrollX
        setBackgroundColor(p.bar)
        newButton.background = Chrome.flatPressable(p.bar, p.raisedHigh)
        newButton.imageTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
            intArrayOf(p.accent, p.textDim)
        )
        rebuild()
        scroll.post { scroll.scrollTo(scrollX, 0) }
    }

    private fun scrollToActive() {
        strip.post {
            val v = strip.getChildAt(active) ?: return@post
            val target = maxOf(0, v.left - dp(28))
            val animatorScale = android.provider.Settings.Global.getFloat(
                context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
            )
            if (animatorScale == 0f) scroll.scrollTo(target, 0) else scroll.smoothScrollTo(target, 0)
        }
    }

    private fun rebuild() {
        strip.removeAllViews()
        for ((index, tab) in tabs.withIndex()) {
            strip.addView(tabView(index, tab, index == active))
        }
    }

    private fun label(text: String, sp: Float, color: Int): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(color)
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun tabView(index: Int, tab: Tab, isActive: Boolean): View {
        val p = Chrome.palette
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
            setPadding(dp(12), 0, dp(if (isActive) 2 else 12), 0)
            background = Chrome.flatPressable(if (isActive) p.raised else p.bar, p.raisedHigh)
            isClickable = true
            isFocusable = true
            contentDescription = tab.title
            contentDescription = if (isActive) "${tab.title}, selected" else tab.title
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                stateDescription = if (isActive) context.getString(R.string.session_selected) else ""
            }
            setOnClickListener {
                if (index != active) it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onSelect?.invoke(index)
            }
            setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onRename?.invoke(index)
                true
            }
        }
        row.addView(label(tab.title, 12f, if (isActive) p.accent else p.textDim))
        if (isActive) {
            val close = ImageView(context).apply {
                setImageResource(R.drawable.ic_close)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(12), dp(12), dp(12), dp(12))
                contentDescription = context.getString(R.string.close_session)
                background = Chrome.flatPressable(0, p.raisedHigh)
                isFocusable = true
                imageTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                    intArrayOf(p.danger, p.textFaint)
                )
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onClose?.invoke(index)
                }
            }
            // 2dp nudge: title stays optically centered against the close target
            row.addView(close, LayoutParams(dp(40), dp(40)).apply { marginStart = dp(2) })
        }
        row.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
        return row
    }
}
