package dev.strait.sdk

import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Opt-out (td2-27, ADR 0002): setEnabled(false) = no reports, no events, no install matching, kept across
 * launches; a link that carries its own destination still reaches onLink. Port of
 * sdk-react-native/test/opt-out.test.ts.
 */
class OptOutTest {
    private val t = 1_800_000_000_000L

    private class Engine(val reply: (String) -> HttpResponse = { HttpResponse(202, """{"matched":false}""") }) : HttpTransport {
        val calls = mutableListOf<String>()
        val bodies = mutableListOf<String?>()
        override fun request(url: String, method: String, jsonBody: String?): HttpResponse {
            calls += URI(url).path
            bodies += jsonBody
            return reply(URI(url).path)
        }
    }

    private fun client(e: Engine, s: KeyValueStore) = StraitClient(StraitConfig(
        publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s,
        device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") }, transport = e, clock = { t },
    ))

    @Test
    fun disabledSendsNothingAndLinksStillRoute() {
        val e = Engine()
        // Empty storage = a first launch (the deferred check is due), plus one report saved earlier.
        val s = MemoryStore().apply {
            data["strait.pendingOpens"] = """[{"openId":"o_1","kind":"direct","route":"app_link","appState":"closed","platform":"android","matched":true,"firstLaunch":false,"at":$t}]"""
        }
        val c = client(e, s)
        val links = mutableListOf<LinkEvent>()
        c.onLink { links += it }
        c.setEnabled(false)
        c.start(null)
        c.handleUrl("acme://product/42")
        assertFalse(c.trackEvent("purchase", value = 5.0, eventId = "ord_1"))
        c.flushOpenReports()
        assertEquals("disabled", c.checkDeferred().reason)
        assertEquals(emptyList(), e.calls)
        assertTrue(links.any { it.matched && it.rawUrl == "acme://product/42" })
        assertEquals(0, c.pendingOpenReports()) // reports saved before the opt-out are deleted
        assertEquals("", s.get("strait.deferredChecked") ?: "") // the check is still due
    }

    @Test
    fun disabledShortLinkStillRoutesThroughLookupWhichRecordsNothing() {
        val e = Engine { path ->
            if (path == "/v1/lookup") HttpResponse(200, """{"matched":true,"longUrl":"https://shop.example/p/42?color=red","linkId":"lnk_42","slug":"sale"}""")
            else HttpResponse(202, "{}")
        }
        val s = MemoryStore()
        val c = client(e, s)
        val links = mutableListOf<LinkEvent>()
        c.onLink { links += it }
        c.setEnabled(false)
        c.start(null)
        c.handleUrl("https://acme.strait.link/sale?utm_source=sms&secret=1")
        c.flushOpenReports()
        assertEquals(listOf("/v1/lookup"), e.calls)
        // Only the key and host + path leave the device: no query, openId, platform, device or app state.
        val body = org.json.JSONObject(e.bodies[0]!!)
        assertEquals(setOf("publishableKey", "url"), body.keySet())
        assertEquals("https://acme.strait.link/sale", body.getString("url"))
        val l = links.single()
        assertTrue(l.matched)
        assertEquals("/p/42", l.path)
        assertEquals(mapOf("color" to "red"), l.params)
        assertEquals(0, c.pendingOpenReports())
        assertEquals("", s.get("strait.lastTap") ?: "")
    }

    @Test
    fun disabledLookupMissKeepsTheEngineReason() {
        val c = client(Engine { HttpResponse(200, """{"matched":false,"reason":"expired"}""") }, MemoryStore())
        val links = mutableListOf<LinkEvent>()
        c.onLink { links += it }
        c.setEnabled(false)
        c.start(null)
        c.handleUrl("https://acme.strait.link/old")
        assertTrue(links.single().let { !it.matched && it.reason == "expired" })
        assertEquals(0, c.pendingOpenReports())
    }

    @Test
    fun disabledLookupFailureIsDisabledAndQueuesNothing() {
        for (reply in listOf<(String) -> HttpResponse>({ HttpResponse(404, """{"error":"not found"}""") }, { throw java.io.IOException("offline") })) {
            val c = client(Engine(reply), MemoryStore())
            val links = mutableListOf<LinkEvent>()
            c.onLink { links += it }
            c.setEnabled(false)
            c.start(null)
            c.handleUrl("https://acme.strait.link/sale")
            assertTrue(links.single().let { !it.matched && it.reason == "disabled" })
            assertEquals(0, c.pendingOpenReports())
        }
    }

    @Test
    fun switchedOffWhileResolveIsInFlightRoutesThroughLookup() {
        // F4: the switch goes off while /v1/resolve is out and that call fails: route via /v1/lookup, not
        // 'network', and save no report to send later.
        lateinit var c: StraitClient
        val e = Engine { path ->
            if (path == "/v1/resolve") { c.setEnabled(false); throw java.io.IOException("offline") }
            HttpResponse(200, """{"matched":true,"longUrl":"https://shop.example/p/42","linkId":"lnk_42"}""")
        }
        val s = MemoryStore()
        c = client(e, s)
        val links = mutableListOf<LinkEvent>()
        c.onLink { links += it }
        c.handleUrl("https://acme.strait.link/sale")
        assertEquals(listOf("/v1/resolve", "/v1/lookup"), e.calls)
        assertTrue(links.single().let { it.matched && it.path == "/p/42" && it.reason == null })
        assertEquals(0, c.pendingOpenReports())
        assertEquals("", s.get("strait.lastTap") ?: "")
    }

    @Test
    fun switchedOffWhileResolveIsInFlightKeepsNoTap() {
        // The reply arrives after the switch went off: the link routes, but no tap is remembered or queued.
        lateinit var c: StraitClient
        val e = Engine { path ->
            if (path == "/v1/resolve") c.setEnabled(false)
            HttpResponse(200, """{"matched":true,"longUrl":"https://shop.example/p/42","linkId":"lnk_42","clickId":"3f2a9c1e-7b4d-4e8a-9f10-2c3d4e5f6a7b"}""")
        }
        val s = MemoryStore()
        c = client(e, s)
        val links = mutableListOf<LinkEvent>()
        c.onLink { links += it }
        c.handleUrl("https://acme.strait.link/sale")
        assertTrue(links.single().matched)
        assertEquals(listOf("/v1/resolve"), e.calls)
        assertEquals(0, c.pendingOpenReports())
        assertEquals("", s.get("strait.lastTap") ?: "")
    }

    @Test
    fun persistsAcrossLaunches() {
        val s = MemoryStore()
        client(Engine(), s).setEnabled(false)
        val e = Engine()
        val c = client(e, s) // next launch, same storage
        assertFalse(c.isEnabled())
        c.start(null)
        c.trackEvent("signup")
        assertEquals(emptyList(), e.calls)
    }

    @Test
    fun reEnablingResumesRunsTheSkippedFirstLaunchCheckAndSendsEvents() {
        val e = Engine()
        val s = MemoryStore()
        val c = client(e, s)
        c.setEnabled(false)
        c.start(null)
        assertEquals(emptyList(), e.calls)
        c.setEnabled(true)
        assertTrue(c.isEnabled())
        assertTrue("/v1/match" in e.calls)
        assertEquals("1", s.get("strait.deferredChecked"))
        assertTrue(c.trackEvent("purchase", eventId = "ord_2"))
        assertTrue("/v1/event" in e.calls)
    }

    // B31 (shared-spec ADR 0015): waitForConsent = off until the app says the person agreed.
    private fun waiting(e: Engine, s: KeyValueStore) = StraitClient(StraitConfig(
        publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s,
        device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") }, transport = e, clock = { t },
        waitForConsent = true,
    ))

    @Test
    fun waitForConsentSendsNothingUntilTheAnswerAndLinksStillRoute() {
        val e = Engine()
        val s = MemoryStore()
        val c = waiting(e, s)
        val links = mutableListOf<LinkEvent>()
        c.onLink { links += it }
        assertFalse(c.isEnabled())
        c.start(null)
        c.handleUrl("acme://product/42")
        assertFalse(c.trackEvent("purchase", eventId = "ord_1"))
        assertEquals(emptyList(), e.calls)
        assertTrue(links.any { it.matched && it.rawUrl == "acme://product/42" })
        assertEquals("", s.get("strait.deferredChecked") ?: "") // the check waits for the answer
    }

    @Test
    fun waitForConsentSetEnabledTrueIsTheConsentAndIsKept() {
        val e = Engine()
        val s = MemoryStore()
        val c = waiting(e, s)
        c.start(null)
        assertEquals(emptyList(), e.calls)
        c.setEnabled(true)
        assertTrue("/v1/match" in e.calls)
        assertEquals("1", s.get("strait.enabled"))
        assertTrue(waiting(Engine(), s).isEnabled()) // next launch
    }

    @Test
    fun waitForConsentKeepsARefusalAndReadsUnreadableStorageAsOff() {
        val s = MemoryStore()
        waiting(Engine(), s).setEnabled(false)
        assertFalse(waiting(Engine(), s).isEnabled())
        val broken = object : KeyValueStore {
            override fun get(key: String): String? = throw IllegalStateException("io")
            override fun set(key: String, value: String) = throw IllegalStateException("io")
        }
        assertFalse(waiting(Engine(), broken).isEnabled())
        assertTrue(client(Engine(), MemoryStore()).isEnabled()) // without the option: on, as before
    }
}
