package com.localair.airplay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.localair.airplay.ambient.AmbientDream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * One line per cast that arrives (#1462): whether localair's screensaver was showing at that moment, whether the
 * screen was on, and, a few seconds later, whether the cast actually took the screen. The takeover's open test is
 * "a real cast arriving while the screensaver is up", and the family casts most days, so this catches it passively.
 *
 * Written to the app's external files dir, readable with no root:
 *   adb shell cat /sdcard/Android/data/com.localair.airplay/files/casts.log
 */
object CastLog {
    private const val TAG = "localair-cast"
    private const val MAX_BYTES = 64 * 1024
    private val main = Handler(Looper.getMainLooper())

    /** Call when a cast arrives, before anything wakes the screen. [took] is asked after [checkMs]. */
    fun arrival(ctx: Context, kind: String, detail: String = "", checkMs: Long = 12_000, took: () -> String) {
        val app = ctx.applicationContext
        val saver = AmbientDream.showing
        val screen = if (app.getSystemService(PowerManager::class.java).isInteractive) "on" else "off"
        main.postDelayed({
            val result = runCatching(took).getOrElse { "error ${it.javaClass.simpleName}" }
            write(app, "$kind screensaver=${if (saver) "showing" else "no"} screen=$screen " +
                "after ${checkMs / 1000}s: $result${if (detail.isNotEmpty()) " ($detail)" else ""}")
        }, checkMs)
    }

    private fun write(ctx: Context, line: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        Log.i(TAG, line)
        runCatching {
            val f = File(ctx.getExternalFilesDir(null), "casts.log")
            if (f.length() > MAX_BYTES) f.writeText(f.readLines().takeLast(200).joinToString("\n", postfix = "\n"))
            f.appendText("$stamp $line\n")
        }.onFailure { Log.w(TAG, "couldn't write casts.log", it) }
    }
}
