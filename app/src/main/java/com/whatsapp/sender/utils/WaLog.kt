package com.whatsapp.sender.utils

import android.util.Log

/**
 * Single point of truth for `android.util.Log` output across the app.
 *
 * Why: 16.05.26 — when we shipped the 1.0 release we had ZERO tagged logs.
 * Diagnosing field issues meant scrolling through `adb logcat -s Supabase-Core`
 * which only shows network noise. With dedicated tags grouped by concern
 * (`WaSender.svc`, `WaSender.send`, etc.) we can do `adb logcat -s WaSender.send:V`
 * and see only what's relevant to the current bug.
 *
 * All methods are no-throw; they swallow any unexpected error inside `Log.*`.
 *
 * Categories:
 *  - SVC      foreground service lifecycle (start, stop, day/round, pause/resume)
 *  - SEND     per-recipient flow (claim, open, paste, sent/failed)
 *  - STATE    state transitions and persistence (load, save, day reset)
 *  - LIMIT    quota / shadow-block / breaker decisions
 *  - NET      Supabase calls (success/failure markers; payloads stay out)
 *  - SCREEN   accessibility classifier verdicts
 *  - ERR      unexpected exceptions
 */
object WaLog {
    private const val ROOT = "WaSender"

    fun svc(msg: String) = log(Log.INFO, "$ROOT.svc", msg)
    fun send(msg: String) = log(Log.INFO, "$ROOT.send", msg)
    fun state(msg: String) = log(Log.INFO, "$ROOT.state", msg)
    fun limit(msg: String) = log(Log.INFO, "$ROOT.limit", msg)
    fun net(msg: String) = log(Log.DEBUG, "$ROOT.net", msg)
    fun screen(msg: String) = log(Log.DEBUG, "$ROOT.screen", msg)

    fun warn(category: String, msg: String) = log(Log.WARN, "$ROOT.$category", msg)
    fun err(category: String, msg: String, t: Throwable? = null) {
        log(Log.ERROR, "$ROOT.$category", if (t != null) "$msg :: ${t.javaClass.simpleName}: ${t.message}" else msg)
    }

    private fun log(priority: Int, tag: String, msg: String) {
        try { Log.println(priority, tag.take(MAX_TAG_LEN), msg) } catch (_: Throwable) { /* never crash on logging */ }
    }

    /** Android caps tag length at 23 chars on API < 26 — we cap on every API for safety. */
    private const val MAX_TAG_LEN = 23
}
