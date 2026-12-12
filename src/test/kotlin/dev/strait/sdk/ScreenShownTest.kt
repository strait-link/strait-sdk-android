package dev.strait.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B29 (shared-spec ADR 0013): the app confirms the screen it opened for the last link open, once, within 30 s.
 * Port of sdk-react-native/test/screen-shown.test.ts.
 */
class ScreenShownTest {
    private val t0 = 1_800_000_000_000L
    private val click = "3f2a9c1e-7b4d-4e8a-9c0f-1a2b3c4d5e6f"
    private val direct = "acme://shop.example/p/1"

    @Test
    fun screenNotePure() {
        assertEquals(30_000L, SCREEN_WINDOW_MS)
        assertEquals(ScreenNote("o-1", "ProductScreen"), screenNote("ProductScreen", "o-1", t0.toDouble(), t0 + 1200))
        assertEquals(ScreenNote("o-1", "S".repeat(64)), screenNote("S".repeat(64), "o-1", t0.toDouble(), t0 + SCREEN_WINDOW_MS))
        assertNull(screenNote("ProductScreen", "o-1", t0.toDouble(), t0 + SCREEN_WINDOW_MS + 1))
        assertNull(screenNote("ProductScreen", "o-1", t0.toDouble(), t0 - 1))
        for (bad in listOf("", "S".repeat(65), "Product Screen", " ProductScreen", "a@b.co", "दुकान", "Shop👟", "A\n")) {
            assertNull(screenNote(bad, "o-1", t0.toDouble(), t0 + 1), bad)
        }
        assertNull(screenNote("ProductScreen", null, t0.toDouble(), t0 + 1))
        assertNull(screenNote("ProductScreen", "", t0.toDouble(), t0 + 1))
        assertNull(screenNote("ProductScreen", "o-1", null, t0 + 1))
        assertNull(screenNote("ProductScreen", "o-1", Double.NaN, t0 + 1))
        assertNull(screenNote("ProductScreen", "o-1", Double.POSITIVE_INFINITY, t0 + 1))
    }

    private class Engine(var reply: (String) -> HttpResponse?) : HttpTransport {
        val calls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, JSONObject>>())
        override fun request(url: String, method: String, jsonBody: String?): HttpResponse {
            val path = URI(url).path
            calls += path to JSONObject(jsonBody ?: "{}")
            return reply(path) ?: throw java.io.IOException("Network request failed")
        }
        fun screens() = synchronized(calls) { calls.filter { it.second.optString("kind") == "screen" }.map { it.second } }
    }

    private fun ok(path: String): HttpResponse? = when (path) {
        "/v1/match" -> HttpResponse(200, """{"matched":false}""")
        "/v1/resolve" -> HttpResponse(200, """{"matched":true,"recorded":true,"longUrl":"https://shop.example/p/1","clickId":"$click"}""")
        else -> HttpResponse(202, """{"ok":true}""")
    }

    private inner class H(
        val engine: Engine = Engine(::ok), val storage: MemoryStore = MemoryStore(), wait: Boolean = false,
        exec: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() },
    ) {
        var t = t0
        val events = mutableListOf<LinkEvent>()
        val client = StraitClient(
            StraitConfig(
                publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = storage,
                device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") }, transport = engine, clock = { t },
                deviceClass = "phone", appVersion = { "2.1.0" }, waitForConsent = wait, executor = exec,
            ),
        ).also { c -> c.onLink { events += it } }
        fun queue(): List<JSONObject> = JSONArray(storage.get("strait.pendingOpens") ?: "[]").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    }

    @Test
    fun oneNoteForTheLastLinkOpen() {
        val h = H()
        h.client.start(direct)
        h.t = t0 + 1500
        h.client.screenShown("ProductScreen")
        val notes = h.engine.screens()
        assertEquals(1, notes.size)
        val n = notes[0]
        assertEquals(
            setOf("publishableKey", "openId", "kind", "screen", "platform", "at", "appVersion", "sdkVersion"), n.keySet(),
            "no url, route, device fields or device class",
        )
        assertEquals("st_pub_test_x", n.getString("publishableKey"))
        assertEquals(h.events[0].id, n.getString("openId"))
        assertEquals("ProductScreen", n.getString("screen"))
        assertEquals("android", n.getString("platform"))
        assertEquals(t0 + 1500, n.getLong("at"))
        assertEquals("2.1.0", n.getString("appVersion"))
        assertTrue(n.getString("sdkVersion").startsWith("android/"))
        h.client.screenShown("ProductScreen") // second call for the same open: nothing
        h.client.screenShown("Other")
        assertEquals(1, h.engine.screens().size)
    }

    @Test
    fun shortLinkCountsAndABadNameKeepsTheOpen() {
        val h = H()
        h.client.start("https://acme.strait.link/sale")
        h.client.screenShown("Product Screen")
        assertEquals(emptyList(), h.engine.screens())
        h.client.screenShown("Sale")
        assertEquals(listOf(h.events[0].id to "Sale"), h.engine.screens().map { it.getString("openId") to it.getString("screen") })
    }

    @Test
    fun matchedDeferredCountsUnmatchedAndDebugCheckDoNot() {
        val matched = Engine { p -> if (p == "/v1/match") HttpResponse(200, """{"matched":true,"clickId":"$click","longUrl":"https://shop.example/p/1"}""") else ok(p) }
        val a = H(matched)
        a.client.start(null)
        a.client.screenShown("ProductScreen")
        assertEquals("deferred", a.events[0].kind)
        assertEquals(listOf(a.events[0].id), a.engine.screens().map { it.getString("openId") })
        a.client.checkDeferred() // the debug re-check records nothing: never a link open
        a.client.screenShown("ProductScreen")
        assertEquals(1, a.engine.screens().size)

        val b = H()
        b.client.start(null)
        b.client.screenShown("Home")
        assertEquals(emptyList(), b.engine.screens())
    }

    @Test
    fun matchedInstallReferrerCounts() {
        val e = Engine { p -> if (p == "/v1/referrer") HttpResponse(200, """{"matched":true,"clickId":"$click","longUrl":"https://shop.example/p/1"}""") else ok(p) }
        var t = t0
        val events = mutableListOf<LinkEvent>()
        val c = StraitClient(
            StraitConfig(
                publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") },
                transport = e, clock = { t }, installReferrer = { "strait_link=lnk_1&strait_click=$click" },
            ),
        ).also { it.onLink { ev -> events += ev } }
        c.start(null)
        t += 2000
        c.screenShown("ProductScreen")
        assertEquals("install_referrer", events[0].route)
        assertEquals(listOf(events[0].id), e.screens().map { it.getString("openId") })
    }

    @Test
    fun nothingAfterTheWindowNorWithoutALinkOpen() {
        val a = H()
        a.client.start(null)
        a.client.screenShown("Home")
        val b = H()
        b.client.start(direct)
        b.t = t0 + SCREEN_WINDOW_MS + 1
        b.client.screenShown("ProductScreen")
        assertEquals(emptyList(), a.engine.screens() + b.engine.screens())
    }

    @Test
    fun aNewLinkOpenReplacesTheOldOne() {
        val h = H()
        h.client.start(direct)
        h.t = t0 + 5000
        h.client.handleUrl("acme://shop.example/p/2")
        h.client.screenShown("ProductScreen")
        assertEquals(2, h.events.size)
        assertEquals(listOf(h.events[1].id), h.engine.screens().map { it.getString("openId") })
    }

    @Test
    fun queuedAsItsOwnEntryFlushedLaterAndA400EndsIt() {
        var offline = true
        val h = H(Engine { p -> if (offline && p == "/v1/open") null else ok(p) })
        h.client.start(direct)
        h.client.screenShown("ProductScreen")
        val q = h.queue()
        val id = h.events[0].id
        assertEquals(listOf(id to "direct", id to "screen"), q.map { it.getString("openId") to it.getString("kind") })
        assertEquals(setOf("type", "openId", "kind", "screen", "platform", "at", "appVersion", "sdkVersion"), q[1].keySet())
        assertEquals("screen", q[1].getString("type"))
        assertEquals(t0, q[1].getLong("at"))
        offline = false
        h.client.flushOpenReports()
        assertEquals(emptyList(), h.queue())
        val sent = h.engine.screens().last()
        assertEquals(setOf("publishableKey", "openId", "kind", "screen", "platform", "at", "appVersion", "sdkVersion"), sent.keySet())
        assertEquals(id, sent.getString("openId"))

        // An engine without ADR 0129 answers 400: done, nothing queued.
        val old = H(Engine { p -> if (p == "/v1/open") HttpResponse(400, """{"error":"invalid_kind"}""") else ok(p) })
        old.client.start(direct)
        old.client.screenShown("ProductScreen")
        assertEquals(1, old.engine.screens().size)
        assertEquals(emptyList(), old.queue().filter { it.optString("kind") == "screen" })
    }

    @Test
    fun offOrWaitingForConsentSendsAndKeepsNothing() {
        val a = H(wait = true)
        a.client.start(direct)
        a.client.screenShown("ProductScreen")
        a.client.setEnabled(true)
        a.client.screenShown("ProductScreen") // the open came while pending: no link open was reported
        assertEquals(emptyList(), a.engine.screens())

        val b = H()
        b.client.start(direct)
        b.client.setEnabled(false)
        b.client.screenShown("ProductScreen")
        b.client.setEnabled(true)
        b.client.screenShown("ProductScreen") // opting out forgot the open
        assertEquals(emptyList(), b.engine.screens())
        assertTrue("screen" !in (b.storage.get("strait.pendingOpens") ?: "[]"))
    }

    // --- R1 (ADR 0013 "Never ahead of its open"): the engine drops a note whose open it has not stored.

    private fun H.queuedKinds() = queue().map { it.getString("openId") to it.getString("kind") }
    private fun Engine.opens() = synchronized(calls) { calls.filter { it.first == "/v1/open" }.map { it.second.getString("openId") to it.second.getString("kind") } }
    /** The open (not the note) answers 503 while [down] says so; everything else as [ok]. */
    private fun openDown(down: () -> Boolean) = Engine(::ok).also { e ->
        e.reply = { p -> if (p == "/v1/open" && down() && synchronized(e.calls) { e.calls.last() }.second.optString("kind") != "screen") HttpResponse(503, "{}") else ok(p) }
    }

    @Test
    fun r1aOpenQueuedOfflineTheNoteIsQueuedBehindItNotSent() {
        val h = H(Engine { p -> if (p == "/v1/open") null else ok(p) })
        h.client.start(direct)
        h.client.screenShown("ProductScreen")
        val id = h.events[0].id
        assertEquals(emptyList(), h.engine.screens())
        assertEquals(listOf(id to "direct", id to "screen"), h.queuedKinds())
    }

    @Test
    fun r1bEngineBackTheOpenGoesBeforeTheNoteAndBothLeave() {
        var offline = true
        val h = H(Engine { p -> if (offline && p == "/v1/open") null else ok(p) })
        h.client.start(direct)
        h.client.screenShown("ProductScreen")
        val before = h.engine.opens().size
        offline = false
        h.client.flushOpenReports()
        val id = h.events[0].id
        assertEquals(listOf(id to "direct", id to "screen"), h.engine.opens().drop(before))
        assertEquals(emptyList(), h.queue())
    }

    @Test
    fun r1cTheOpenFailsAgainTheNoteIsNotSentAndStays() {
        var offline = true
        val e = openDown { true }
        val inner = e.reply
        e.reply = { p -> if (offline && p == "/v1/open") null else inner(p) }
        val h = H(e)
        h.client.start(direct)
        h.client.screenShown("ProductScreen")
        offline = false
        h.client.flushOpenReports()
        val id = h.events[0].id
        assertEquals(emptyList(), h.engine.screens())
        assertEquals(listOf(id to "direct", id to "screen"), h.queuedKinds())
    }

    @Test
    fun r1cANoteSavedAheadOfItsOpenWaitsForIt() {
        val storage = MemoryStore()
        val note = JSONObject().put("type", "screen").put("openId", "o-1").put("kind", "screen").put("screen", "ProductScreen").put("platform", "android").put("at", t0)
        val open = JSONObject().put("openId", "o-1").put("kind", "direct").put("route", "app_link").put("appState", "cold").put("platform", "android").put("matched", true).put("firstLaunch", false).put("at", t0)
        storage.set("strait.pendingOpens", JSONArray().put(note).put(open).toString())
        val a = H(openDown { true }, storage)
        a.client.flushOpenReports()
        assertEquals(emptyList(), a.engine.screens())
        assertEquals(listOf("o-1" to "screen", "o-1" to "direct"), a.queuedKinds())

        // The open gets through: it leaves, the note stays one more round, then goes.
        val b = H(storage = storage)
        b.client.flushOpenReports()
        assertEquals(listOf("o-1" to "direct"), b.engine.opens())
        assertEquals(listOf("o-1" to "screen"), b.queuedKinds())
        b.client.flushOpenReports()
        assertEquals(listOf("o-1" to "direct", "o-1" to "screen"), b.engine.opens())
        assertEquals(emptyList(), b.queue())
    }

    @Test
    fun r1dOpenSentFineTheNoteGoesAtOnce() {
        val h = H()
        h.client.start(direct)
        h.client.screenShown("ProductScreen")
        val id = h.events[0].id
        assertEquals(listOf(id to "direct", id to "screen"), h.engine.opens())
        assertEquals(emptyList(), h.queue())
    }

    @Test
    fun r1eOffOrPendingWithAnOpenQueuedSendsAndAddsNothing() {
        val a = H(Engine { p -> if (p == "/v1/open") null else ok(p) })
        a.client.start(direct)
        a.client.setEnabled(false)
        a.client.screenShown("ProductScreen")
        assertEquals(emptyList(), a.engine.screens())
        assertEquals(emptyList(), a.queue())

        val b = H(wait = true)
        b.client.start(direct)
        b.client.screenShown("ProductScreen")
        assertEquals(emptyList(), b.engine.screens())
        assertEquals(emptyList(), b.queue())
    }

    // --- R1 second pass (ADR 0013): an open still being sent counts as pending until the engine answers.

    /** The engine holds its answer to the first open report (/v1/open or /v1/resolve) until [release]; each job on its own thread. */
    private inner class Held(url: String = direct) {
        private val gate = java.util.concurrent.CompletableFuture<Int>()
        private val first = java.util.concurrent.atomic.AtomicBoolean(true)
        private val jobs = java.util.concurrent.Phaser(1)
        private val engine = Engine(::ok).also { e ->
            e.reply = { p ->
                val isOpen = (p == "/v1/resolve" || p == "/v1/open") && synchronized(e.calls) { e.calls.last() }.second.optString("kind") != "screen"
                if (isOpen && first.getAndSet(false)) HttpResponse(gate.get(5, java.util.concurrent.TimeUnit.SECONDS), ok(p)!!.body) else ok(p)
            }
        }
        val h = H(engine, exec = java.util.concurrent.Executor { job -> jobs.register(); Thread { try { job.run() } finally { jobs.arriveAndDeregister() } }.start() })
        init {
            h.client.start(url)
            val until = System.currentTimeMillis() + 5000
            while (first.get() && System.currentTimeMillis() < until) Thread.sleep(5) // the open is out
            Thread.sleep(50)
        }
        fun release(status: Int) { gate.complete(status); jobs.arriveAndAwaitAdvance() } // and every job done
        fun calledScreen() { h.client.screenShown("ProductScreen"); Thread.sleep(100) }
    }

    @Test
    fun r2aOpenInFlightNoNoteYetThe2xxAnswerReleasesIt() {
        val x = Held()
        x.calledScreen()
        assertEquals(emptyList(), x.h.engine.screens())
        x.release(202)
        val id = x.h.events[0].id
        assertEquals(listOf(id to "direct", id to "screen"), x.h.engine.opens())
        assertEquals(emptyList(), x.h.queue())
    }

    @Test
    fun r2aShortLinkTheNoteWaitsForTheResolve() {
        val x = Held("https://acme.strait.link/sale")
        x.calledScreen()
        assertEquals(emptyList(), x.h.engine.screens())
        x.release(200)
        assertEquals(1, x.h.engine.screens().size)
    }

    @Test
    fun r2bOpenInFlightFails5xxTheNoteIsQueuedBehindIt() {
        val x = Held()
        x.calledScreen()
        x.release(503)
        val id = x.h.events[0].id
        assertEquals(emptyList(), x.h.engine.screens())
        assertEquals(listOf(id to "direct", id to "screen"), x.h.queuedKinds())
    }

    @Test
    fun r2cOpenInFlightAnswered4xxTheNoteGoes() {
        val x = Held()
        x.calledScreen()
        x.release(400)
        assertEquals(1, x.h.engine.screens().size)
        assertEquals(emptyList(), x.h.queue())
    }

    @Test
    fun r2dAListenerCallingScreenShownDuringTheLinkEventWaitsForTheOpen() {
        val h = H()
        h.client.onLink { h.client.screenShown("ProductScreen") } // inline executor: same thread, before the report
        h.client.start(direct)
        val id = h.events[0].id
        assertEquals(listOf(id to "direct", id to "screen"), h.engine.opens())
    }

    @Test
    fun neverThrows() {
        val h = H(Engine { throw IllegalStateException("boom") })
        h.client.start(direct)
        h.client.screenShown("ProductScreen")
    }
}
