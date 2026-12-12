package dev.strait.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * GAP-9 (ADR 0001 amendment 12 Dec 2026): `waitForConsent = true` treats "no stored answer" as off until the
 * app calls setEnabled. A stored answer always wins; the option off (default) is today's behaviour.
 */
class WaitForConsentTest {
    private class Engine : HttpTransport {
        val calls = mutableListOf<String>()
        override fun request(url: String, method: String, jsonBody: String?): HttpResponse {
            calls += java.net.URI(url).path
            return HttpResponse(202, """{"matched":false}""")
        }
    }

    private class BrokenStore : KeyValueStore {
        override fun get(key: String): String? = throw IllegalStateException("unreadable")
        override fun set(key: String, value: String) = throw IllegalStateException("unwritable")
    }

    private fun client(e: Engine, s: KeyValueStore, wait: Boolean? = null) = StraitClient(
        if (wait == null) StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s,
            device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") }, transport = e,
        ) else StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = s,
            device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") }, transport = e, waitForConsent = wait,
        ),
    )

    private fun exercise(c: StraitClient) {
        c.start(null)
        c.handleUrl("acme://product/42")
        c.trackEvent("purchase", value = 5.0, eventId = "ord_1")
        c.flushOpenReports()
        c.checkDeferred()
    }

    @Test
    fun pendingConsentSendsNothingAndKeepsNothing() {
        val e = Engine()
        val s = MemoryStore()
        val c = client(e, s, wait = true)
        assertFalse(c.isEnabled())
        exercise(c)
        assertEquals(emptyList(), e.calls)
        assertEquals(0, c.pendingOpenReports())
        assertEquals("", s.get("strait.lastTap") ?: "")
        assertEquals("", s.get("strait.deferredChecked") ?: "") // the first-launch check is still due
        assertEquals(null, s.get("strait.enabled")) // nothing stored until the app answers
    }

    @Test
    fun agreeingRunsTheSkippedFirstLaunchCheckAndCallsHappen() {
        val e = Engine()
        val s = MemoryStore()
        val c = client(e, s, wait = true)
        c.start(null)
        assertEquals(emptyList(), e.calls)
        c.setEnabled(true)
        assertTrue(c.isEnabled())
        assertEquals("1", s.get("strait.enabled"))
        assertTrue("/v1/match" in e.calls)
        assertEquals("1", s.get("strait.deferredChecked"))
        assertTrue(c.trackEvent("signup", eventId = "e_1"))
        assertTrue("/v1/event" in e.calls)
    }

    @Test
    fun refusingStoresOffAndSendsNothing() {
        val e = Engine()
        val s = MemoryStore()
        val c = client(e, s, wait = true)
        c.setEnabled(false)
        assertEquals("0", s.get("strait.enabled"))
        exercise(c)
        assertEquals(emptyList(), e.calls)
    }

    @Test
    fun storedYesWinsOverTheOption() {
        val e = Engine()
        val c = client(e, MemoryStore().apply { data["strait.enabled"] = "1" }, wait = true)
        assertTrue(c.isEnabled())
        c.start(null)
        assertTrue("/v1/match" in e.calls)
    }

    @Test
    fun storedNoWinsWithAndWithoutTheOption() {
        for (wait in listOf(true, false)) {
            val e = Engine()
            val c = client(e, MemoryStore().apply { data["strait.enabled"] = "0" }, wait = wait)
            assertFalse(c.isEnabled())
            exercise(c)
            assertEquals(emptyList(), e.calls)
        }
    }

    @Test
    fun unreadableStoreWithTheOptionIsOff() {
        val e = Engine()
        val c = client(e, BrokenStore(), wait = true)
        assertFalse(c.isEnabled())
        exercise(c)
        assertEquals(emptyList(), e.calls)
    }

    @Test
    fun defaultIsUnchangedNoAnswerAndUnreadableStoreMeanOn() {
        for (wait in listOf<Boolean?>(null, false)) {
            val e = Engine()
            val c = client(e, MemoryStore(), wait = wait)
            assertTrue(c.isEnabled())
            c.start(null)
            assertTrue("/v1/match" in e.calls)
            assertTrue(client(Engine(), BrokenStore(), wait = wait).isEnabled())
        }
    }
}
