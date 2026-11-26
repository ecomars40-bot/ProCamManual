package app.procam

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView

/** Design tokens shared by every screen. */
object Theme {
    val chip = Color.argb(170, 22, 22, 26)
    val panel = Color.argb(200, 16, 16, 20)
    val accent = Color.rgb(255, 86, 52)
    val ok = Color.rgb(60, 200, 120)
    val warn = Color.rgb(255, 196, 0)
    val text = Color.WHITE
    val dim = Color.rgb(150, 150, 160)
}

class Ui(private val ctx: Context) {
    fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    fun pill(text: String, onClick: () -> Unit) = TextView(ctx).apply {
        this.text = text
        setTextColor(Theme.text); textSize = 12f; gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = rounded(Theme.chip, 14)
        setOnClickListener { onClick() }
    }
}
