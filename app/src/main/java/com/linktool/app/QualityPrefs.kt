package com.linktool.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Quality choice for media downloads.
 *
 * Before a media download starts, when the engine offers formats
 * that differ meaningfully, the user picks one -- each option shown
 * with its file size (best quality / smaller file). The pick is
 * remembered as the default for next time. Settings offers a toggle:
 * "always ask" (default) or "always best".
 *
 * The choice is wired at the MediaEngine boundary (Downloader passes
 * QualityPrefs.choose as the format chooser). In v1.0.0 the media
 * engine is a stub that throws before offering any format, so the
 * picker cannot be exercised yet; direct file downloads have a
 * single file, so no choice is offered for them.
 */
object QualityPrefs {
    const val MODE_ASK = "ask"
    const val MODE_BEST = "best"

    private fun prefs(context: Context) =
        context.getSharedPreferences("linktool", Context.MODE_PRIVATE)

    fun mode(context: Context): String =
        prefs(context).getString("quality_mode", MODE_ASK) ?: MODE_ASK

    fun setMode(context: Context, mode: String) {
        prefs(context).edit().putString("quality_mode", mode).apply()
    }

    fun lastChoiceId(context: Context): String? =
        prefs(context).getString("quality_last_choice", null)

    fun rememberChoice(context: Context, id: String) {
        prefs(context).edit().putString("quality_last_choice", id).apply()
    }

    private fun bestOf(options: List<MediaEngine.FormatOption>): MediaEngine.FormatOption =
        options.firstOrNull { it.isBest }
            ?: options.maxByOrNull { it.sizeBytes }
            ?: options[0]

    /** Pick a format from what the engine offers. */
    suspend fun choose(
        context: Context,
        options: List<MediaEngine.FormatOption>
    ): MediaEngine.FormatOption? {
        if (options.isEmpty()) return null
        if (options.size == 1) return options[0]
        if (mode(context) == MODE_BEST) return bestOf(options)
        val activity = context as? Activity ?: return bestOf(options)
        return try {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val labels = options.map { opt ->
                        val size = if (opt.sizeBytes > 0) " — ${formatSize(opt.sizeBytes)}" else ""
                        opt.label + size
                    }.toTypedArray()
                    val last = lastChoiceId(context)
                    val checked = options.indexOfFirst { it.id == last }
                        .takeIf { it >= 0 }
                        ?: options.indexOfFirst { it.isBest }.takeIf { it >= 0 }
                        ?: 0
                    AlertDialog.Builder(activity)
                        .setTitle("קלייַב קוואַליטעט")
                        .setSingleChoiceItems(labels, checked) { dialog, which ->
                            rememberChoice(context, options[which].id)
                            if (cont.isActive) cont.resume(options[which])
                            dialog.dismiss()
                        }
                        .setNegativeButton("אָפּזאָגן") { dialog, _ ->
                            if (cont.isActive) cont.resume(null)
                            dialog.dismiss()
                        }
                        .setOnCancelListener {
                            if (cont.isActive) cont.resume(null)
                        }
                        .show()
                }
            }
        } catch (e: Exception) {
            bestOf(options)
        }
    }

    /** Settings toggle: "always ask" or "always best". */
    fun showModeDialog(activity: Activity) {
        val modes = arrayOf("פֿרעגן יעדעס מאָל", "שטענדיק בעסטע")
        val current = if (mode(activity) == MODE_BEST) 1 else 0
        AlertDialog.Builder(activity)
            .setTitle("קוואַליטעט")
            .setSingleChoiceItems(modes, current) { dialog, which ->
                setMode(activity, if (which == 1) MODE_BEST else MODE_ASK)
                dialog.dismiss()
            }
            .setNegativeButton("אָפּזאָגן", null)
            .show()
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
            else -> String.format(Locale.US, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
        }
    }
}
