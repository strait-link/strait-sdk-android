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

    private class Engine(val replies: Map<String, String>) : HttpTransport {
        val paths = mutableListOf<String>()
        override fun request(url: String, method: String, jsonBody: String?): HttpResponse {
            val path = URI(url).path
            paths += path
            return HttpResponse(200, replies[path] ?: """{"matched":false,"recorded":true}""")
        }
    }

    private class Run(val client: StraitClient, val engine: Engine) {
        val events = mutableListOf<LinkEvent>()
        val prompts = mutableListOf<AppUpdateInfo>()
        init {
            client.onLink { events += it }
            client.onUpdateRequired { prompts += it }
        }
    }

    private fun run(
        replies: Map<String, String>, app: String?, firstLaunch: Boolean = false, referrer: String? = null,
    ): Run {
        val s = MemoryStore().apply { if (!firstLaunch) data["strait.deferredChecked"] = "1" }
        val e = Engine(replies)
        return Run(StraitClient(StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s,
            installReferrer = { referrer }, device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") },
            transport = e, clock = { 1_800_000_000_000L }, appVersion = { app },
        )), e)
    }

    @Test
    fun tooOldLinkIsNotDeliveredAndTheHookRunsOncePerLaunch() {
        val r = run(mapOf("/v1/resolve" to reply("3.10")), app = "3.9")
        r.client.handleUrl("https://acme.strait.link/sale")
        r.client.handleUrl("https://acme.strait.link/other")
        assertTrue(r.events.isEmpty(), "a too-old app never gets the link")
        assertEquals(listOf(AppUpdateInfo("3.9", "3.10", store, "https://acme.strait.link/sale")), r.prompts)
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
}
