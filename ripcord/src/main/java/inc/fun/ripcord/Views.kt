package inc.`fun`.ripcord

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal fun Context.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

internal fun Context.label(size: Float, tint: Int) = TextView(this).apply {
    textSize = size
    setTextColor(tint)
    gravity = Gravity.CENTER
}

internal fun Context.pill(primary: Boolean) = Button(this).apply {
    isAllCaps = false
    textSize = 17f
    typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    minimumHeight = dp(60)
    stateListAnimator = null
    filterTouchesWhenObscured = true
    setTextColor(if (primary) Color.BLACK else 0xffe6e6e6.toInt())
    val shape = GradientDrawable().apply {
        cornerRadius = dp(30).toFloat()
        setColor(if (primary) Color.WHITE else 0xff262626.toInt())
    }
    background = RippleDrawable(ColorStateList.valueOf(0x40808080), shape, null)
}

internal fun View.keepClearOfSystemBars() = setOnApplyWindowInsetsListener { v, insets ->
    val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
    insets
}

/** The phone character on a circle that grows with the sound the phone hears. */
internal class LevelView(context: Context) : View(context) {
    private val face = requireNotNull(context.getDrawable(R.drawable.phone))
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var level = 0f
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun setLevel(value: Float) {
        // Rises at once and falls gently, so a short word stays visible.
        level = maxOf(value, level * .8f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f
        val full = minOf(minOf(width, height) / 2f, context.dp(150).toFloat())
        paint.color = 0x663678ff
        canvas.drawCircle(x, y, full * (.5f + .5f * level), paint)
        paint.color = 0xff1f4fb8.toInt()
        canvas.drawCircle(x, y, full * .5f, paint)
        val half = (full * .41f).toInt()
        face.setBounds(x.toInt() - half, y.toInt() - half, x.toInt() + half, y.toInt() + half)
        face.draw(canvas)
    }
}

/** A title, the character, a line of help and up to two buttons. */
internal class PageView(context: Context) : LinearLayout(context) {
    private val title = context.label(24f, 0xffe6e6e6.toInt()).apply { isAccessibilityHeading = true }
    private val art = LevelView(context)
    private val help = context.label(15f, 0xffa1a1a6.toInt()).apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private val main = context.pill(true)
    private val other = context.pill(false)

    init {
        orientation = VERTICAL
        setPadding(context.dp(30), context.dp(40), context.dp(30), context.dp(24))
        val wrap = LayoutParams.WRAP_CONTENT
        addView(title, LayoutParams.MATCH_PARENT, wrap)
        addView(art, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(help, LayoutParams(LayoutParams.MATCH_PARENT, wrap).apply { bottomMargin = context.dp(20) })
        addView(main, LayoutParams.MATCH_PARENT, wrap)
        addView(other, LayoutParams(LayoutParams.MATCH_PARENT, wrap).apply { topMargin = context.dp(12) })
    }

    fun show(title: String, help: String, level: Float, button: String, tap: () -> Unit, second: String? = null, secondTap: () -> Unit = {}) {
        // The page is shown again for every change in level, so leave unchanged words alone.
        if (this.title.text.toString() != title) this.title.text = title
        if (this.help.text.toString() != help) this.help.text = help
        art.setLevel(level)
        if (main.text.toString() != button) main.text = button
        main.setOnClickListener { tap() }
        other.visibility = if (second == null) GONE else VISIBLE
        if (second != null && other.text.toString() != second) other.text = second
        other.setOnClickListener { secondTap() }
    }
}
