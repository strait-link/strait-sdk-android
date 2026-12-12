package dev.strait.sdk

import org.json.JSONObject
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * J15 (lane LEDGER-SDK plan, engine ADR 0240): the workspace sets a minimum app version per OS on the Apps page;
 * the engine sends `appUpdate` on /v1/resolve, /v1/lookup, /v1/match and /v1/referrer. An app older than the
 * minimum does not get the link; `onUpdateRequired` runs instead, at most once per launch.
 */
class AppUpdateTest {
    private val store = "https://play.google.com/store/apps/details?id=in.hilltopshoes.app"

    @Test
    fun compareVersions() {
        assertEquals(-1, compareVersions("3.9", "3.10"))
        assertEquals(1, compareVersions("3.10", "3.9"))
        assertEquals(0, compareVersions("4", "4.0.0"))
        assertEquals(0, compareVersions("4.0.0", "4"))
        assertEquals(0, compareVersions("3.10.1-beta", "3.10.1"))
        assertEquals(-1, compareVersions("3.10.1-beta", "3.10.2"))
        assertEquals(1, compareVersions("10.0", "9.99"))
        assertEquals(0, compareVersions(" 2.1 ", "2.1"))
        assertNull(compareVersions("beta", "1.0"))
        assertNull(compareVersions("", "1.0"))
        assertNull(compareVersions("1.0", "v2"))
        assertNull(compareVersions("99999999999999999999", "1"), "a segment past Int is garbage, not a crash")
    }

    @Test
    fun isTooOld() {
        assertTrue(isTooOld("3.9", "3.10"))
        assertEquals(false, isTooOld("3.10", "3.10"))
        assertEquals(false, isTooOld("4", "4.0.0"))
        assertEquals(false, isTooOld(null, "3.10"), "unknown app version = never too old")
        assertEquals(false, isTooOld("garbage", "3.10"))
        assertEquals(false, isTooOld("1.0", "garbage"))
    }

    @Test
    fun parsesAppUpdate() {
        val json = JSONObject("""{"appUpdate":{"ios":{"minVersion":"3.10"},"android":{"minVersion":"3.9","storeUrl":"$store"}}}""")
        assertEquals(AppUpdateRule("3.9", store), replyAppUpdate(json, "android"))
        assertEquals(AppUpdateRule("3.10", null), replyAppUpdate(json, "ios"))
        assertNull(replyAppUpdate(JSONObject("""{"matched":true}"""), "android"))
        assertNull(replyAppUpdate(JSONObject("""{"appUpdate":{"ios":{"minVersion":"3.9"}}}"""), "android"))
        assertNull(replyAppUpdate(JSONObject("""{"appUpdate":{"android":{"minVersion":3}}}"""), "android"))
        assertNull(replyAppUpdate(JSONObject("""{"appUpdate":"x"}"""), "android"))
        assertNull(replyAppUpdate(null, "android"))
    }

    @Test
    fun sheetWordsAndStoreFallback() {
        assertEquals("This page needs a newer Hilltop app. It takes about a minute.", UpdateSheet.line("Hilltop"))
        assertEquals("This page needs a newer version of this app. It takes about a minute.", UpdateSheet.line(null))
        assertEquals("Update on Google Play", UpdateSheet.UPDATE)
        val info = AppUpdateInfo("3.9", "3.10", null, "https://acme.strait.link/sale")
        assertEquals(store, UpdateSheet.storeUrl(info, "in.hilltopshoes.app"))
        assertEquals("https://x.test/y", UpdateSheet.storeUrl(info.copy(storeUrl = "https://x.test/y"), "in.hilltopshoes.app"))
    }

    private fun reply(min: String?): String {
        val update = if (min == null) "" else ""","appUpdate":{"android":{"minVersion":"$min","storeUrl":"$store"}}"""
        return """{"matched":true,"recorded":true,"longUrl":"https://shop.example/p/42","linkId":"lnk_42"$update}"""
    }

    private class Engine(var replies: Map<String, String>) : HttpTransport {
        val paths = mutableListOf<String>()
        val bodies = mutableListOf<Pair<String, JSONObject?>>()
        override fun request(url: String, method: String, jsonBody: String?): HttpResponse {
            val path = URI(url).path
            paths += path
            bodies += path to jsonBody?.let { JSONObject(it) }
            return HttpResponse(200, replies[path] ?: """{"matched":false,"recorded":true}""")
        }
    }

    private class Run(val client: StraitClient, val engine: Engine, val store: MemoryStore) {
        val events = mutableListOf<LinkEvent>()
        val prompts = mutableListOf<AppUpdateInfo>()
        init {
            client.onLink { events += it }
            client.onUpdateRequired { prompts += it }
        }
    }

    private fun run(
        replies: Map<String, String>, app: String?, firstLaunch: Boolean = false, referrer: String? = null,
        store: MemoryStore? = null, now: Long = T0, waitForConsent: Boolean = false,
    ): Run {
        val s = store ?: MemoryStore().apply { if (!firstLaunch) data["strait.deferredChecked"] = "1" }
        val e = Engine(replies)
        return Run(StraitClient(StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s,
            installReferrer = { referrer }, device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") },
            transport = e, clock = { now }, appVersion = { app }, waitForConsent = waitForConsent,
        )), e, s)
    }

    @Test
    fun tooOldLinkIsNotDeliveredAndTheHookRunsForEveryWithheldLink() {
        val r = run(mapOf("/v1/resolve" to reply("3.10")), app = "3.9")
        r.client.handleUrl("https://acme.strait.link/sale")
        r.client.handleUrl("https://acme.strait.link/other")
        assertTrue(r.events.isEmpty(), "a too-old app never gets the link")
        assertEquals(listOf(
            AppUpdateInfo("3.9", "3.10", store, "https://acme.strait.link/sale"),
            AppUpdateInfo("3.9", "3.10", store, "https://acme.strait.link/other"),
        ), r.prompts, "L43-2: the hook runs for every withheld link")
        val late = mutableListOf<LinkEvent>()
        r.client.onLink { late += it }
        assertTrue(late.isEmpty(), "nor is it replayed to a later subscriber")
    }

    @Test
    fun newEnoughAppGetsTheLink() {
        val r = run(mapOf("/v1/resolve" to reply("3.10")), app = "3.10.0")
        r.client.handleUrl("https://acme.strait.link/sale")
        assertEquals(listOf("https://shop.example/p/42"), r.events.map { it.url })
        assertTrue(r.prompts.isEmpty())
    }

    @Test
    fun noMinimumOrUnknownVersionDeliversAsBefore() {
        val a = run(mapOf("/v1/resolve" to reply(null)), app = "1.0")
        a.client.handleUrl("https://acme.strait.link/sale")
        val b = run(mapOf("/v1/resolve" to reply("3.10")), app = null)
        b.client.handleUrl("https://acme.strait.link/sale")
        assertEquals(1, a.events.size)
        assertEquals(1, b.events.size)
        assertTrue(a.prompts.isEmpty() && b.prompts.isEmpty())
    }

    @Test
    fun optedOutLookupIsGatedToo() {
        val r = run(mapOf("/v1/lookup" to reply("4")), app = "3.9")
        r.client.setEnabled(false)
        r.client.handleUrl("https://acme.strait.link/sale")
        assertEquals(listOf("/v1/lookup"), r.engine.paths)
        assertTrue(r.events.isEmpty())
        assertEquals(listOf("4"), r.prompts.map { it.minVersion })
        assertEquals("", r.store.data[KEPT] ?: "", "off: the link is not kept (F43-1)")
    }

    @Test
    fun deferredReferrerAndMatchAreGated() {
        val viaReferrer = run(mapOf("/v1/referrer" to reply("3.10")), app = "3.9", firstLaunch = true, referrer = "strait_link=lnk_42")
        viaReferrer.client.start(null)
        assertTrue(viaReferrer.events.isEmpty())
        assertEquals(listOf(AppUpdateInfo("3.9", "3.10", store, "https://shop.example/p/42")), viaReferrer.prompts)
        val viaMatch = run(mapOf("/v1/match" to reply("3.10")), app = "3.9", firstLaunch = true)
        viaMatch.client.start(null)
        assertTrue(viaMatch.events.isEmpty())
        assertEquals(1, viaMatch.prompts.size)
    }

    @Test
    fun noHookStillWithholdsTheLink() {
        val s = MemoryStore().apply { data["strait.deferredChecked"] = "1" }
        val c = StraitClient(StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s,
            device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") },
            transport = Engine(mapOf("/v1/resolve" to reply("3.10"))), appVersion = { "3.9" },
        ))
        val events = mutableListOf<LinkEvent>()
        c.onLink { events += it }
        c.handleUrl("https://acme.strait.link/sale")
        assertTrue(events.isEmpty())
    }

    // F43-1: "Strait keeps the link for a day" (book frame J15, contract B30)

    private fun kept(url: String, at: Long, min: String) = JSONObject().put("url", url).put("at", at).put("minVersion", min).toString()
    private fun keptValue(s: MemoryStore) = s.data[KEPT]?.let { JSONObject(it) }
    private fun stored() = MemoryStore().apply { data["strait.deferredChecked"] = "1" }
    private val tooOld = mapOf("/v1/resolve" to reply("3.10"))

    @Test
    fun pendingUpdateLinkDuePure() {
        val s = kept("https://shop.example/p/1", T0, "3.10")
        assertEquals(86_400_000L, UPDATE_LINK_TTL_MS)
        assertEquals("https://shop.example/p/1", pendingUpdateLinkDue(s, "3.10", T0))
        assertEquals("https://shop.example/p/1", pendingUpdateLinkDue(s, "3.10.0", T0 + UPDATE_LINK_TTL_MS - 1))
        assertNull(pendingUpdateLinkDue(s, "3.9.9", T0 + 1))
        assertNull(pendingUpdateLinkDue(s, null, T0 + 1))
        assertNull(pendingUpdateLinkDue(s, "3.10", T0 + UPDATE_LINK_TTL_MS))
        assertNull(pendingUpdateLinkDue(s, "3.10", T0 - 1))
        for (bad in listOf(null, "", "{", "null", "[]", """{"url":"u","at":true,"minVersion":"3"}""", """{"url":"u","at":"$T0","minVersion":"3"}""")) {
            assertNull(pendingUpdateLinkDue(bad, "9", T0 + 1), bad)
        }
    }

    @Test
    fun withheldLinkIsKeptAndTheNewestTapWins() {
        val r = run(tooOld, app = "3.9")
        r.client.handleUrl("https://acme.strait.link/sale")
        val v = keptValue(r.store)!!
        assertEquals("https://shop.example/p/42", v.getString("url"))
        assertEquals(T0, v.getLong("at"))
        assertEquals("3.10", v.getString("minVersion"))
        r.engine.replies = mapOf("/v1/resolve" to reply("3.10").replace("p/42", "p/9"))
        r.client.handleUrl("https://acme.strait.link/other")
        assertEquals("https://shop.example/p/9", keptValue(r.store)!!.getString("url"))
    }

    @Test
    fun afterTheUpdateTheNextStartDeliversItOnceAsADirectOpen() {
        val s = stored()
        run(tooOld, app = "3.9", store = s).client.handleUrl("https://acme.strait.link/sale")
        val next = run(tooOld, app = "3.10", store = s, now = T0 + 60_000)
        next.client.start(null)
        assertEquals(listOf(Triple("direct", true, "https://shop.example/p/42")), next.events.map { Triple(it.kind, it.matched, it.url) })
        assertEquals(AppStateAtLink.CLOSED, next.events.single().appState)
        assertTrue(next.prompts.isEmpty())
        assertEquals("", s.data[KEPT])
        val opens = next.engine.bodies.filter { it.first == "/v1/open" }.map { it.second?.optString("kind") }
        assertEquals(listOf("direct"), opens)
        assertTrue("/v1/resolve" !in next.engine.paths, "the destination itself, not the short link again")
        val again = run(tooOld, app = "3.10", store = s, now = T0 + 120_000)
        again.client.start(null)
        assertTrue(again.events.isEmpty(), "once ever")
    }

    @Test
    fun aFailedClearDeliversNothing() {
        val s = object : KeyValueStore {
            val data = HashMap<String, String>().apply { put("strait.deferredChecked", "1"); put(KEPT, kept("https://shop.example/p/1", T0, "3.10")) }
            override fun get(key: String) = data[key]
            override fun set(key: String, value: String) { if (key == KEPT) error("disk full") else data[key] = value }
        }
        val events = mutableListOf<LinkEvent>()
        val c = StraitClient(StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s,
            device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") },
            transport = Engine(tooOld), clock = { T0 + 1000 }, appVersion = { "3.10" },
        ))
        c.onLink { events += it }
        c.start(null)
        assertTrue(events.isEmpty())
    }

    @Test
    fun stillTooOldOnTheNextStartKeepsIt() {
        val s = stored().apply { data[KEPT] = kept("https://shop.example/p/1", T0, "3.10") }
        val next = run(tooOld, app = "3.9.5", store = s, now = T0 + 1000)
        next.client.start(null)
        assertTrue(next.events.isEmpty())
        assertEquals(kept("https://shop.example/p/1", T0, "3.10"), s.data[KEPT])
    }

    @Test
    fun expiredOrInvalidIsClearedAndNothingDelivered() {
        for (value in listOf(kept("https://shop.example/p/1", T0 - UPDATE_LINK_TTL_MS, "3.10"), "{oops", kept("", T0, "3.10"))) {
            val s = stored().apply { data[KEPT] = value }
            val next = run(tooOld, app = "4", store = s)
            next.client.start(null)
            assertTrue(next.events.isEmpty(), value)
            assertEquals("", s.data[KEPT], value)
        }
    }

    @Test
    fun l43SecondGatedLinkCallsTheHookAgainAndANonGatedLinkIsDelivered() {
        val r = run(tooOld, app = "3.9")
        r.client.handleUrl("https://acme.strait.link/sale")
        r.engine.replies = mapOf("/v1/resolve" to reply("3.10").replace("p/42", "p/2"))
        r.client.handleUrl("https://acme.strait.link/two")
        assertEquals(2, r.prompts.size)
        assertEquals("https://shop.example/p/2", keptValue(r.store)!!.getString("url"))
        r.engine.replies = mapOf("/v1/resolve" to reply(null).replace("p/42", "p/3"))
        r.client.handleUrl("https://acme.strait.link/three")
        assertEquals(listOf("https://shop.example/p/3"), r.events.map { it.url })
        assertEquals(2, r.prompts.size)
    }

    @Test
    fun offClearsItAndConsentPendingKeepsAndDeliversNothing() {
        val a = run(tooOld, app = "3.9")
        a.client.handleUrl("https://acme.strait.link/sale")
        assertTrue(!a.store.data[KEPT].isNullOrEmpty())
        a.client.setEnabled(false)
        assertEquals("", a.store.data[KEPT])

        val value = kept("https://shop.example/p/1", T0, "3.10")
        val s2 = stored().apply { data[KEPT] = value }
        val b = run(tooOld, app = "3.10", store = s2, now = T0 + 1, waitForConsent = true)
        b.client.start(null)
        assertTrue(b.events.isEmpty())
        assertEquals(value, s2.data[KEPT])

        val c = run(mapOf("/v1/lookup" to reply("3.10")), app = "3.9", waitForConsent = true)
        c.client.handleUrl("https://acme.strait.link/sale")
        assertEquals(1, c.prompts.size)
        assertNull(c.store.data[KEPT])
    }

    private companion object {
        const val KEPT = "strait.pendingUpdateLink"
        const val T0 = 1_800_000_000_000L
    }
}
