package dev.strait.sdk

import org.json.JSONObject
import org.json.JSONTokener

/*
 * J15 "please update the app" (engine ADR 0240). The workspace sets a minimum app version per OS on the
 * dashboard Apps page; the engine sends it as `appUpdate` on /v1/resolve, /v1/lookup, /v1/match and
 * /v1/referrer. An app older than that does not get the link (it would land on the wrong page):
 * [StraitClient.onUpdateRequired] runs instead, for every such link (L43-2). The link is kept for a day and
 * delivered on the first start after the update (contract B30).
 *
 * Pure JVM like the rest of this SDK: it can't draw. [UpdateSheet] holds the sheet's words and store link;
 * the README's "When the app is too old for a link" has the Dialog your app shows with them.
 */

/** What [StraitClient.onUpdateRequired] gets when a link needs a newer app. */
data class AppUpdateInfo(
    /** The running app's version ([StraitConfig.appVersion]). */
    val appVersion: String,
    /** The lowest version the workspace set on the dashboard Apps page. */
    val minVersion: String,
    /** The app's Google Play page from the engine, or null ([UpdateSheet.storeUrl] builds one). */
    val storeUrl: String?,
    /** The link that was not opened. */
    val url: String?,
)

/** The J15 sheet's words (the design book's) and its store link. */
object UpdateSheet {
    const val TITLE = "Update the app to see this"
    const val UPDATE = "Update on Google Play"
    const val NOT_NOW = "Not now"

    /** The line under the title; [appName] = your app's label, or null when unknown. */
    @JvmStatic
    fun line(appName: String?): String =
        if (appName.isNullOrBlank()) "This page needs a newer version of this app. It takes about a minute."
        else "This page needs a newer $appName app. It takes about a minute."

    /** The engine's store link, else your app's Google Play page ([packageName] = context.packageName). */
    @JvmStatic
    fun storeUrl(info: AppUpdateInfo, packageName: String): String =
        info.storeUrl ?: "https://play.google.com/store/apps/details?id=$packageName"
}

/** The engine's `appUpdate.<os>`. */
internal data class AppUpdateRule(val minVersion: String, val storeUrl: String?)

internal fun replyAppUpdate(json: JSONObject?, os: String): AppUpdateRule? {
    val rule = (json?.opt("appUpdate") as? JSONObject)?.opt(os) as? JSONObject ?: return null
    val min = rule.opt("minVersion") as? String ?: return null
    return AppUpdateRule(min, rule.opt("storeUrl") as? String)
}

/** The leading numeric part (`^\d+(\.\d+)*`) as integers; null when there is none. */
private fun versionSegments(v: String): List<Int>? {
    val parts = ArrayList<Int>()
    for (piece in v.trim().split('.')) {
        val digits = piece.takeWhile { it in '0'..'9' }
        val n = digits.toIntOrNull() ?: break
        parts += n
        if (digits.length < piece.length) break // "1-beta": the numeric part ends here
    }
    return parts.ifEmpty { null }
}

/** -1, 0 or 1 comparing the leading numeric parts segment by segment (missing = 0); null when either has none. */
internal fun compareVersions(a: String, b: String): Int? {
    val x = versionSegments(a) ?: return null
    val y = versionSegments(b) ?: return null
    for (i in 0 until maxOf(x.size, y.size)) {
        val l = x.getOrElse(i) { 0 }
        val r = y.getOrElse(i) { 0 }
        if (l != r) return if (l < r) -1 else 1
    }
    return 0
}

/** True only when both versions parse and the app's is lower. Unknown = never too old. */
internal fun isTooOld(appVersion: String?, minVersion: String): Boolean =
    appVersion != null && compareVersions(appVersion, minVersion) == -1

/** F43-1 (contract B30): a link withheld by the update gate is kept this long (`strait.pendingUpdateLink`). */
internal const val UPDATE_LINK_TTL_MS: Long = 86_400_000

/**
 * The kept link to deliver on this start, or null. [stored] = `{"url","at","minVersion"}` as saved by the gate:
 * due when it parses, `url` is a non-empty string, `at` is a number, `0 <= now - at < UPDATE_LINK_TTL_MS`, and
 * [appVersion] is at least `minVersion` by the gate's own compare ([compareVersions]).
 */
internal fun pendingUpdateLinkDue(stored: String?, appVersion: String?, now: Long): String? {
    val kept = keptUpdateLink(stored, now) ?: return null
    val min = kept.second ?: return null
    val cmp = compareVersions(appVersion ?: return null, min) ?: return null
    return if (cmp >= 0) kept.first else null
}

/** The kept link (url, minVersion) when it is valid and inside its day (still too old or not); else null (clear it). */
internal fun keptUpdateLink(stored: String?, now: Long): Pair<String, String?>? {
    val v = runCatching { JSONTokener(stored ?: return null).nextValue() }.getOrNull() as? JSONObject ?: return null
    val url = v.opt("url") as? String
    val at = v.opt("at") as? Number
    if (url.isNullOrEmpty() || at == null || !at.toDouble().isFinite()) return null
    val age = now - at.toDouble()
    return if (age >= 0 && age < UPDATE_LINK_TTL_MS) url to (v.opt("minVersion") as? String) else null
}
