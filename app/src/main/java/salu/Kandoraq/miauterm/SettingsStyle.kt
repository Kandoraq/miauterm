package salu.Kandoraq.miauterm

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.preference.PreferenceFragmentCompat
import androidx.recyclerview.widget.RecyclerView
import salu.Kandoraq.miauterm.view.Chrome

internal class SettingsStyle(private val fragment: PreferenceFragmentCompat) {

    private val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun install() {
        val p = Chrome.palette
        fragment.setDivider(null)
        fragment.setDividerHeight(0)
        fragment.listView.setBackgroundColor(p.bg)
        fragment.listView.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) = style(view)
            override fun onChildViewDetachedFromWindow(view: View) {}
        })
        for (index in 0 until fragment.listView.childCount) {
            style(fragment.listView.getChildAt(index))
        }
    }

    private fun forState(color: Int): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(Chrome.withAlpha(color, 110), color)
    )

    private fun style(view: View) {
        val p = Chrome.palette
        val density = view.resources.displayMetrics.density
        val title = view.findViewById<TextView>(android.R.id.title)
        val summary = view.findViewById<TextView>(android.R.id.summary)
        val switch = view.findViewById<View>(androidx.preference.R.id.switchWidget) as? SwitchCompat
        val icon = view.findViewById<ImageView>(android.R.id.icon)
        val hasSummary = summary != null && summary.visibility == View.VISIBLE && !summary.text.isNullOrBlank()
        val hasIcon = icon != null && icon.visibility == View.VISIBLE

        view.minimumHeight = 0
        if (!hasSummary && !hasIcon) {
            view.background = Chrome.flatPressable(p.bg, p.raisedHigh)
            view.isFocusable = true
            title?.setTextColor(p.textDim)
            title?.textSize = 12f
            title?.setTypeface(mediumTypeface)
            title?.setPadding(0, (16 * density).toInt(), 0, (8 * density).toInt())
            return
        }

        view.setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
        view.elevation = 0f
        view.background = Chrome.flatPressable(p.bg, p.raised)

        title?.setTextColor(forState(p.text))
        title?.textSize = 14f
        title?.setTypeface(mediumTypeface)
        summary?.setTextColor(forState(p.textFaint))
        summary?.textSize = 12f
        icon?.imageTintList = ColorStateList.valueOf(p.textFaint)
        icon?.layoutParams?.let { params ->
            params.width = (20 * density).toInt()
            params.height = (20 * density).toInt()
            icon.layoutParams = params
        }
        if (switch != null) {
            val checked = intArrayOf(android.R.attr.state_checked)
            switch.showText = false
            switch.thumbTintList = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(p.accent, p.textFaint))
            switch.trackTintList = ColorStateList(
                arrayOf(checked, intArrayOf()),
                intArrayOf(p.accentSoft, p.raisedHigh)
            )
        }
    }
}
