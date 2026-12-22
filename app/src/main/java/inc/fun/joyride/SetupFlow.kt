package inc.`fun`.joyride

import android.content.Context
import android.os.Build
import inc.`fun`.joyride.skydive.SkydiveChip
import inc.`fun`.joyride.skydive.SkydiveVideoPictures
import java.io.File

internal enum class Page { WELCOME, SIGN_IN, ACCESS, MICROPHONE, BUTTON, VIDEO, CHIP, HOME, SETTINGS }

/** Setup's pages in order. TVs differ in hardware, so theirs ends with checks that only need doing once.
 * CHIP isn't a step of its own: it opens from VIDEO. */
internal fun setupPages(tv: Boolean, checked: Boolean) = buildList {
    add(Page.SIGN_IN)
    add(Page.ACCESS)
    if (tv && !checked) {
        add(Page.MICROPHONE)
        add(Page.BUTTON)
        add(Page.VIDEO)
    }
}

/** What decides how well Joyride works on this TV, to compare TVs or report one it doesn't fully support. */
internal fun hardwareReport(context: Context): String {
    val mediatek = listOf("/system_ext/lib", "/vendor/lib", "/system_ext/lib64", "/vendor/lib64")
        .any { File("$it/vendor.mediatek.hardware.capture-V1-ndk.so").exists() }
    val screenshotMs = SkydiveVideoPictures.prefs(context).getLong("screenshot_ms", 0)
    return listOf(
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
        "Chip: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL} (${Build.HARDWARE})",
        "Live pictures during video: " + when {
            SkydiveChip.enabled(context) -> "capture chip on"
            SkydiveChip.supported -> "capture chip available, but off"
            mediatek -> "this TV has MediaTek's capture hardware, but Joyride can't use it on this model yet"
            else -> "no capture chip found, so ordinary screenshots or a still picture"
        },
        "Last screenshot during video: " + if (screenshotMs > 0) "$screenshotMs ms (${SkydiveVideoPictures.QUICK_MS} ms or less is smooth)"
            else "not measured yet",
        "Microphones: " + MicCheck.microphones(context).ifEmpty { listOf("none found") }.joinToString()
    ).joinToString("\n\n")
}
