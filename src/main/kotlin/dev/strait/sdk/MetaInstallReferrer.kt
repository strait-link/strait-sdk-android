package dev.strait.sdk

/**
 * Meta install referrer (GAP-16, engine ADR 0263): an install from a Facebook or Instagram ad, as the Facebook,
 * Instagram and Facebook Lite apps report it to the advertiser's app through a content provider
 * (https://developers.facebook.com/docs/app-ads/meta-install-referrer). Sent as `metaInstallReferrer` with the install,
 * next to the Play `installReferrer`; the engine turns it into the install's source and, with the app's Install
 * Referrer Decryption Key saved in Strait, its campaign, ad set and ad. The encrypted part is never opened on the phone.
 *
 * Your manifest needs, inside `<manifest>`:
 * ```xml
 * <queries>
 *   <package android:name="com.facebook.katana" />
 *   <package android:name="com.instagram.android" />
 *   <package android:name="com.facebook.lite" />
 * </queries>
 * ```
 * and the config: `metaInstallReferrer = metaInstallReferrerReader(applicationContext, "<your Facebook app id>")`.
 */
data class MetaInstallReferrer(
    /** The provider's `install_referrer` column, as read. */
    val referrer: String,
    /** The provider's `is_ct` column: true = a click, false = a view; null = not given. */
    val clickThrough: Boolean? = null,
)

/** The providers, in the order Meta's sample reads them: Facebook, Instagram, Facebook Lite. */
internal val META_REFERRER_PROVIDERS = listOf(
    "com.facebook.katana.provider.InstallReferrerProvider",
    "com.instagram.contentprovider.InstallReferrerProvider",
    "com.facebook.lite.provider.InstallReferrerProvider",
)
internal val META_REFERRER_COLUMNS = arrayOf("install_referrer", "is_ct", "actual_timestamp")
private val META_APP_ID = Regex("^[0-9]{5,20}$")

/**
 * The first provider row with an `install_referrer`, or null. [query] answers one row's columns for a content URI
 * (null = no app, no row, or not allowed). A Facebook app id that is not digits is never put in a URI.
 */
internal fun readMetaInstallReferrer(metaAppId: String, query: (uri: String) -> Map<String, Any?>?): MetaInstallReferrer? {
    if (!META_APP_ID.matches(metaAppId)) return null
    for (authority in META_REFERRER_PROVIDERS) {
        val row = try { query("content://$authority/$metaAppId") } catch (_: Throwable) { null } ?: continue
        val referrer = (row["install_referrer"] as? String)?.takeIf { it.isNotEmpty() && it.length <= INSTALL_REFERRER_MAX } ?: continue
        val ct = when (val v = row["is_ct"]) { is Number -> v.toInt(); is String -> v.toIntOrNull(); else -> null }
        return MetaInstallReferrer(referrer, ct?.let { it == 1 })
    }
    return null
}

/** The wire field: `{ referrer, clickThrough? }`, or null to leave it out. */
internal fun metaInstallReferrerField(m: MetaInstallReferrer?): org.json.JSONObject? =
    m?.takeIf { it.referrer.isNotEmpty() && it.referrer.length <= INSTALL_REFERRER_MAX }?.let { r ->
        org.json.JSONObject().put("referrer", r.referrer).apply { r.clickThrough?.let { put("clickThrough", it) } }
    }

/**
 * A reader for [StraitConfig.metaInstallReferrer] on Android: queries the three providers through the app's
 * ContentResolver (by reflection: the SDK has no Android dependency). Blocking; the SDK calls it off the main thread,
 * once, on the install's first launch. Any failure (no Meta app, an old one, missing `<queries>`) = null.
 */
fun metaInstallReferrerReader(context: Any, metaAppId: String): () -> MetaInstallReferrer? = {
    readMetaInstallReferrer(metaAppId) { uri -> queryOneRow(context, uri) }
}

private fun queryOneRow(context: Any, uri: String): Map<String, Any?>? {
    val resolver = context.javaClass.getMethod("getContentResolver").invoke(context)
    val uriClass = Class.forName("android.net.Uri")
    val parsed = uriClass.getMethod("parse", String::class.java).invoke(null, uri)
    val cursor = resolver.javaClass.getMethod("query", uriClass, Array<String>::class.java, String::class.java, Array<String>::class.java, String::class.java)
        .invoke(resolver, parsed, META_REFERRER_COLUMNS, null, null, null) ?: return null
    val c = cursor.javaClass
    try {
        if (c.getMethod("moveToFirst").invoke(cursor) != true) return null
        val out = HashMap<String, Any?>()
        for (name in META_REFERRER_COLUMNS) {
            val i = c.getMethod("getColumnIndex", String::class.java).invoke(cursor, name) as Int
            if (i < 0) continue
            out[name] = if (name == "install_referrer") c.getMethod("getString", Int::class.javaPrimitiveType).invoke(cursor, i)
            else c.getMethod("getLong", Int::class.javaPrimitiveType).invoke(cursor, i)
        }
        return out
    } finally {
        c.getMethod("close").invoke(cursor)
    }
}
