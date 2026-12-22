package dev.strait.sdk

import java.net.URI
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Contract B33 (shared-spec ADR 0017, engine ADR 0271): setPushToken for uninstall tracking.
 * Port of sdk-react-native/test/push-token.test.ts.
 */
class PushTokenTest {
    private val day = 86_400_000L
    private val t0 = 1_800_000_000_000L
    private val tap = "7b0c6a7e-3d1f-4b7a-9c2e-1f0a2b3c4d5e"
    private val token = "fcm_token_aaaaaaaaaaaaaaaaaaaa:APA91b"

    private class Rig(platform: String = "android", status: Int = 202) {
        var now = 1_800_000_000_000L
        val store = MemoryStore()
        val pushes = mutableListOf<JSONObject>()
        val client = StraitClient(StraitConfig(
            publishableKey = "st_pub_test_x", endpoint = "https://acme.strait.link", storage = store, platform = platform,
            device = { DeviceFields(411, 2.625, "en", "Asia/Kolkata") }, clock = { now }, appVersion = { "2.1.0" },
            transport = object : HttpTransport {
                override fun request(url: String, method: String, jsonBody: String?): HttpResponse {
                    if (URI(url).path == "/v1/push-token") {
                        pushes += JSONObject(jsonBody!!)
                        return HttpResponse(status, """{"ok":true,"recorded":true}""")
                    }
                    return HttpResponse(202, "{}")
                }
            },
        ))
    }

    @Test
    fun sendsOnceWithInstallTapAgainAfterADayAndANewTokenCarriesTheOld() {
        val r = Rig()
        r.store.data["strait.installTap"] = installTapValue(tap, t0 - day)
        r.client.setPushToken(token)
        r.client.setPushToken(token)
        assertEquals(1, r.pushes.size)
        val b = r.pushes[0]
        assertEquals(token, b.getString("token"))
        assertEquals("android", b.getString("platform"))
        assertEquals(tap, b.getString("clickId"))
        assertEquals("2.1.0", b.getString("appVersion"))
        assertFalse(b.has("previousToken"))
        assertEquals(token, JSONObject(r.store.data["strait.pushToken"]!!).getString("token"))
        r.now += day - 1
        r.client.setPushToken(token)
        assertEquals(1, r.pushes.size)
        r.now += 1
        r.client.setPushToken(token)
        assertEquals(2, r.pushes.size)
        r.client.setPushToken("fcm_token_bbbbbbbbbbbbbbbbbbbb:APA91b")
        assertEquals(token, r.pushes[2].getString("previousToken"))
    }

    @Test
    fun aFailedSendIsNotRememberedAndNoInstallTapMeansNoClickId() {
        val r = Rig(status = 503)
        r.client.setPushToken(token)
        r.client.setPushToken(token)
        assertEquals(2, r.pushes.size)
        assertFalse(r.pushes[0].has("clickId"))
        assertNull(r.store.data["strait.pushToken"])
    }

    @Test
    fun switchingOffForgetsTheTokenOnceAndSendsNothingAfter() {
        val r = Rig()
        r.client.setPushToken(token)
        r.client.setEnabled(false)
        val forget = r.pushes[1]
        assertEquals(setOf("publishableKey", "platform", "token", "forget"), forget.keys().asSequence().toSet())
        assertTrue(forget.getBoolean("forget"))
        assertEquals("", r.store.data["strait.pushToken"])
        r.client.setPushToken(token)
        r.client.setEnabled(false)
        assertEquals(2, r.pushes.size)
    }

    @Test
    fun blankTokensAndOtherPlatformsSendNothing() {
        val other = Rig(platform = "other")
        other.client.setPushToken(token)
        val blank = Rig()
        blank.client.setPushToken("  ")
        assertEquals(0, other.pushes.size + blank.pushes.size)
    }

    @Test
    fun pushTokenDueAndIsUninstallCheck() {
        assertEquals(PushTokenDue(true), pushTokenDue(null, token, t0))
        assertEquals(PushTokenDue(true), pushTokenDue("not json", token, t0))
        assertFalse(pushTokenDue(pushTokenValue(token, t0), token, t0 + 1).send)
        assertTrue(pushTokenDue(pushTokenValue(token, t0), token, t0 - 1).send)
        assertEquals(PushTokenDue(true, "old_token_000000000000"), pushTokenDue(pushTokenValue("old_token_000000000000", t0), token, t0))
        assertTrue(isUninstallCheck(mapOf("strait_uninstall_check" to "1")))
        assertFalse(isUninstallCheck(mapOf("title" to "Sale")))
        assertFalse(isUninstallCheck(null))
    }
}
