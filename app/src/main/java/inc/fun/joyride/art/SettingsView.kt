package inc.`fun`.joyride.art

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import inc.`fun`.joyride.R

/** One row, or a section heading when it has no action. */
internal class Setting(val title: String, val value: String = "", val chosen: Boolean = false,
                       val enabled: Boolean = true, val action: (() -> Unit)? = null)

/** A list of rows. Starts on the row [selected], or else the chosen one, and reports each row opened so a page can return to it. */
internal class SettingsView(context: Context, title: String, back: () -> Unit, private val selected: Int = -1,
                            step: String = "", private val opened: (Int) -> Unit = {}) : LinearLayout(context) {
    private val rows = LinearLayout(context).apply { orientation = VERTICAL }
    private var shown = emptyList<Setting>()

    init {
        orientation = VERTICAL
        setPagePadding(top = context.dp(4))
        clipToPadding = false // The Back button sits in the padding; keep its focus ring whole.
        clipChildren = false
        addView(context.pageHeader(step, back), MATCH_PARENT, context.dp(48))
        addView(context.title(title).apply { gravity = Gravity.START }, MATCH_PARENT, WRAP_CONTENT)
        addView(rows, MATCH_PARENT, WRAP_CONTENT)
    }

    /** Updates rows in place when only their values changed, so the remote keeps its place. */
    fun show(settings: List<Setting>) {
        val same = settings.map { it.title } == shown.map { it.title }
        shown = settings
        if (!same) rows.removeAllViews()
        settings.forEachIndexed { index, setting ->
            val row = if (same) rows.getChildAt(index) as LinearLayout else row(setting).also { rows.addView(it) }
            if (setting.action == null) return@forEachIndexed
            (row.getChildAt(1) as TextView).apply {
                text = setting.value
                visibility = if (setting.value.isEmpty()) GONE else VISIBLE
            }
            row.setOnClickListener {
                opened(index)
                setting.action.invoke()
            }
        }
        val first = listOf(selected, settings.indexOfFirst { it.chosen }, settings.indexOfFirst { it.action != null }).first { it >= 0 }
        if (!same) rows.getChildAt(first)?.isFocusedByDefault = true
    }

    private fun row(setting: Setting) = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        if (setting.action == null) {
            setPadding(context.dp(16), context.dp(24), 0, context.dp(8))
            addView(context.label(setting.title, 14, 0xff67b3ff.toInt(), 600).apply {
                gravity = Gravity.START
                isAccessibilityHeading = true
            })
            return@apply
        }
        minimumHeight = context.dp(60)
        setPadding(context.dp(16), context.dp(11), context.dp(16), context.dp(11))
        layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(6) }
        val shape = GradientDrawable().apply { cornerRadius = context.dp(16).toFloat(); setColor(0xff1c1c1e.toInt()) }
        background = RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape, null)
        filterTouchesWhenObscured = true
        remoteFocus(16)
        isSelected = setting.chosen
        isEnabled = setting.enabled
        if (!setting.enabled) alpha = .45f
        addView(context.label(setting.title + if (setting.chosen) " ✓" else "", 17, ink).apply { gravity = Gravity.START })
        addView(context.label("", 14).apply {
            gravity = Gravity.START
            setPadding(0, context.dp(3), 0, 0)
        })
    }
}

/** Joy inside a ring that grows with the microphone's level. */
internal class LevelView(context: Context) : View(context) {
    private val joy = requireNotNull(context.getDrawable(R.drawable.cursor))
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
        val full = minOf(width, height) / 2f
        paint.color = 0x663678ff
        canvas.drawCircle(x, y, full * (.5f + .5f * level), paint)
        paint.color = 0xff1f4fb8.toInt()
        canvas.drawCircle(x, y, full * .5f, paint)
        val half = (full * .36f).toInt()
        joy.setBounds(x.toInt() - half, y.toInt() - half, x.toInt() + half, y.toInt() + half)
        joy.draw(canvas)
    }
}

/** A remote button's name, drawn like the button. */
internal fun Context.keyCap(name: String) = FrameLayout(this).apply {
    addView(label(name, 26, ink, 600).apply {
        setPadding(dp(30), dp(20), dp(30), dp(20))
        background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(0xff262626.toInt())
            setStroke(dp(2), 0xff408bff.toInt())
        }
    }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
}
