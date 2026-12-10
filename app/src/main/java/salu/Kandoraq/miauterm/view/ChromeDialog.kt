package salu.Kandoraq.miauterm.view

import android.content.DialogInterface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

object ChromeDialog {

    fun style(dialog: AlertDialog, onShow: () -> Unit = {}): AlertDialog {
        val p = Chrome.palette
        val density = dialog.context.resources.displayMetrics.density
        dialog.window?.setBackgroundDrawable(
            InsetDrawable(ColorDrawable(p.bar), 0)
        )
        val applyColors = {
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
                setTextColor(p.text)
                setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL))
                textSize = 18f
            }
            dialog.findViewById<TextView>(android.R.id.message)?.apply {
                setTextColor(p.textDim)
                textSize = 14f
            }
            val pad = (12 * density).toInt()
            dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.apply {
                background = Chrome.flatPressable(p.accentStrong, Chrome.mix(p.accentStrong, p.fg, 0.18f))
                setTextColor(p.onAccent)
                setPadding(pad * 2, pad, pad * 2, pad)
            }
            for (which in intArrayOf(DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL)) {
                dialog.getButton(which)?.apply {
                    background = Chrome.flatPressable(p.raised, p.raisedHigh)
                    setTextColor(p.text)
                    setPadding(pad * 2, pad, pad * 2, pad)
                }
            }
        }
        if (dialog.isShowing) {
            applyColors()
            onShow()
        } else {
            dialog.setOnShowListener {
                applyColors()
                onShow()
            }
        }
        return dialog
    }
}

fun AlertDialog.Builder.showInChrome(): AlertDialog = ChromeDialog.style(create()).also { it.show() }
