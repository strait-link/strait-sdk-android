package dev.strait.sdk

import org.json.JSONObject
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * GAP-16 (engine ADR 0263): the Meta install referrer is read from the Facebook, Instagram and Facebook Lite
 * providers (in that order, first row wins) and sent as `metaInstallReferrer` with the install, only on the call
 * that records it.
 */
class MetaInstallReferrerTest {
    private val blob = """{"utm_campaign":"fb4a","utm_content":{"source":{"data":"ab12","nonce":"0123456789abcdef01234567"},"a":1,"t":2},"utm_source":"apps.facebook.com"}"""

    @Test
    fun readsTheProvidersInOrderFirstRowWins() {
        val asked = mutableListOf<String>()
        val r = readMetaInstallReferrer("1234567890") { uri ->
            asked += uri
            if (uri.contains("instagram")) mapOf("install_referrer" to blob, "is_ct" to 0L, "actual_timestamp" to 1765700000L) else null
        }
        assertEquals(listOf(
            "content://com.facebook.katana.provider.InstallReferrerProvider/1234567890",
            "content://com.instagram.contentprovider.InstallReferrerProvider/1234567890",
        ), asked)
        assertEquals(MetaInstallReferrer(blob, false), r)
    }

    @Test
    fun nothingWithoutADigitsAppIdOrARow() {
        var asked = 0
        assertNull(readMetaInstallReferrer("123/../x") { asked++; null })
        assertEquals(0, asked)
        assertNull(readMetaInstallReferrer("1234567890") { null })
        assertNull(readMetaInstallReferrer("1234567890") { mapOf("install_referrer" to "") })
        assertNull(readMetaInstallReferrer("1234567890") { throw SecurityException("no <queries>") })
        assertEquals(MetaInstallReferrer(blob, true), readMetaInstallReferrer("1234567890") { mapOf("install_referrer" to blob, "is_ct" to 1L) })
        assertEquals(MetaInstallReferrer(blob, null), readMetaInstallReferrer("1234567890") { mapOf("install_referrer" to blob) })
    }

    @Test
    fun fieldRule() {
        assertEquals("""{"referrer":"x","clickThrough":true}""", metaInstallReferrerField(MetaInstallReferrer("x", true)).toString())
        assertEquals("""{"referrer":"x"}""", metaInstallReferrerField(MetaInstallReferrer("x")).toString())
        assertNull(metaInstallReferrerField(MetaInstallReferrer("a".repeat(4097))))
        assertNull(metaInstallReferrerField(null))
    }

    private class Engine : HttpTransport {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        override fun request(url: String, method: String, jsonBody: String?): HttpResponse {
            calls += URI(url).path to JSONObject(jsonBody ?: "{}")
            return HttpResponse(200, """{"matched":false}""")
        }
    }

    private fun client(e: Engine, meta: MetaInstallReferrer?, s: KeyValueStore = MemoryStore(), platform: String = "android") =
        StraitClient(StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s, platform = platform,
            installReferrer = { "utm_source=apps.facebook.com&utm_campaign=fb4a" }, device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") },
            transport = e, clock = { 1_800_000_000_000L }, metaInstallReferrer = { meta },
        ))

    @Test
    fun sentWithTheInstallOnly() {
        val e = Engine()
        client(e, MetaInstallReferrer(blob, true)).start(null)
        val body = e.calls.single { it.first == "/v1/match" }.second
        assertEquals(blob, body.getJSONObject("metaInstallReferrer").getString("referrer"))
        assertTrue(body.getJSONObject("metaInstallReferrer").getBoolean("clickThrough"))
        assertTrue(body.has("installReferrer"))
    }

    @Test
    fun leftOutWhenThereIsNoneOrOffAndroid() {
        val none = Engine()
        client(none, null).start(null)
        assertFalse(none.calls.single { it.first == "/v1/match" }.second.has("metaInstallReferrer"))
        val crash = Engine()
        StraitClient(StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") },
            transport = crash, clock = { 1_800_000_000_000L }, metaInstallReferrer = { throw IllegalStateException("resolver") },
        )).start(null)
        assertFalse(crash.calls.single { it.first == "/v1/match" }.second.has("metaInstallReferrer"))
        val web = Engine()
        client(web, MetaInstallReferrer(blob, true), platform = "web").start(null)
        assertFalse(web.calls.single { it.first == "/v1/match" }.second.has("metaInstallReferrer"))
    }
}
