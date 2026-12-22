package inc.`fun`.joyride.skydive

import android.content.Context

/**
 * How the AI gets pictures while a video plays. TVs differ: on some, each screenshot freezes the video for a tenth
 * of a second, so take the best way this one supports. Anywhere else, Couchdive simply takes 3 screenshots a second.
 */
internal enum class SkydiveVideoPictures {
    /** Live from the capture hardware. */
    CHIP,
    /** Ordinary screenshots, about 3 a second. */
    SCREENSHOTS,
    /** The last picture resent, with a fresh one twice a minute and whenever it's needed. */
    STILL;

    /** The owner's preference for TVs where the hardware can't be used. */
    enum class Choice { AUTOMATIC, SMOOTH, LIVE }

    companion object {
        // Up to about three video frames; the test TV takes 100 to 180 ms when a screenshot freezes the video.
        // shortcut: measures how long Android takes to answer, not dropped frames, which apps can't see; hence Choice.
        const val QUICK_MS = 50L

        fun pick(chip: Boolean, choice: Choice, screenshotMs: Long) = when {
            chip -> CHIP
            choice == Choice.LIVE -> SCREENSHOTS
            choice == Choice.AUTOMATIC && screenshotMs <= QUICK_MS -> SCREENSHOTS
            else -> STILL
        }

        fun prefs(context: Context) = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
        fun choice(context: Context) = prefs(context).getString("video_pictures", null).let { saved ->
            Choice.entries.firstOrNull { it.name == saved } ?: Choice.AUTOMATIC
        }
        fun setChoice(context: Context, choice: Choice) =
            prefs(context).edit().putString("video_pictures", choice.name).apply()
    }
}
