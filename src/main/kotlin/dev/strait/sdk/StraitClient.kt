package dev.strait.sdk

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/*
 * The Strait link client: a pure-JVM port of sdk-react-native/src/strait.ts.
 * Everything Android-specific (Intents, ProcessLifecycleOwner,
 * InstallReferrerClient, SharedPreferences, display metrics) is injected
 * through StraitConfig, so the logic runs and is tested on a plain JVM.
 * See README.md for the Android wiring.
 */

/** One link the app received, for every case (B9). */
data class LinkEvent(
    /** Unique per open (`newOpenId`); also the id Strait records this open under. */
    val id: String,
    /** "direct" = the app was opened by a link; "deferred" = link tapped before install. */
    val kind: String,
    /** app_link · custom_scheme · install_referrer · fingerprint · push (see [LinkRoute]). */
    val route: String,
    /** closed · background · foreground (see [AppStateAtLink]). */
    val appState: String,
    val matched: Boolean,
    /** Why it didn't match: not_found, expired, password_protected, network, no_match, invalid_url, ... */
    val reason: String? = null,
    /** The URL the OS gave the app (direct links). */
    val rawUrl: String? = null,
    /** The destination to navigate to. */
    val url: String? = null,
    val path: String? = null,
    val params: Map<String, String>? = null,
    val linkId: String? = null,
    /** Time spent resolving, ms. */
    val ms: Long,
    val at: Long,
    /**
     * Deferred links only: the referral code the tap carried (the tap's
     * `?strait_ref=`, else the link's `referralCode`), when the engine sends
     * one. Who invited this install; reward them from your server (the
     * `referral.converted` webhook). Referrals are a preview (contract B21).
     */
    val referralCode: String? = null,
    /**
     * Deferred links only: how the engine matched and how sure it is, e.g.
     * `MatchInfo("fingerprint", "probable")`. Null when not matched or the
     * engine doesn't send it (engine ADR 0081).
     */
    val match: MatchInfo? = null,
)

/**
 * How the engine matched a deferred link and how sure it is (engine ADR 0081).
 * [method]: install_referrer · clipboard · fingerprint · test.
 * [confidence]: exact · high · probable (install_referrer and clipboard are exact).
 */
data class MatchInfo(val method: String, val confidence: String)

/**
 * Fired the moment a link arrives, before it's resolved: show an
 * "Opening link..." state until the [LinkEvent] with the same [id] arrives.
 */
data class LinkStart(
    val id: String,
    val kind: String,
    val appState: String,
    val rawUrl: String? = null,
    val at: Long,
)

/** Persistent key/value storage (SharedPreferences on Android). */
interface KeyValueStore {
    fun get(key: String): String?
    fun set(key: String, value: String)
}

/** In-memory store (tests / when no persistence is supplied). */
class MemoryStore : KeyValueStore {
    val data = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = data[key]
    override fun set(key: String, value: String) { data[key] = value }
}

/** [retryAfter]: the response's `Retry-After` header, if any (the open/event queue's backoff floor, C1). */
data class HttpResponse @JvmOverloads constructor(val status: Int, val body: String?, val retryAfter: String? = null) {
    val ok: Boolean get() = status in 200..299
}

/**
 * Blocking HTTP transport. Throw on network failure (no connection, timeout);
 * return any HTTP status (4xx/5xx included) as an [HttpResponse].
 */
fun interface HttpTransport {
    fun request(url: String, method: String, jsonBody: String?): HttpResponse
}

/** Default transport: java.net.HttpURLConnection (available on Android + JVM). */
class UrlConnectionTransport(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 10_000,
) : HttpTransport {
    override fun request(url: String, method: String, jsonBody: String?): HttpResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Accept", "application/json")
            // Names only the SDK: Android's default UA carries the phone model (Dalvik/... <model> Build/...).
            // No version: the engine's test-mode phone key hashes the UA (ADR 0071), so a version would
            // unpin a registered test phone at every SDK upgrade.
            conn.setRequestProperty("User-Agent", "strait-android")
            if (jsonBody != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            return HttpResponse(status, body, conn.getHeaderField("Retry-After"))
        } finally {
            conn.disconnect()
        }
    }
}

/** Java callers (the Capacitor plugin) keep compiling as parameters are added at the end ([JvmOverloads]). */
class StraitConfig @JvmOverloads constructor(
    /** Workspace publishable key (st_pub_live_...), Dashboard -> Get started. Never the secret key. */
    val publishableKey: String,
    /** Your Strait link host, e.g. https://go.yourbrand.com */
    val endpoint: String,
    /** Extra hosts that serve your short links (custom domains, coming soon), e.g. "https://go.brand.com". */
    val linkHosts: List<String> = emptyList(),
    /** Persists "deferred check done" and unsent open reports across launches (SharedPreferences). */
    val storage: KeyValueStore = MemoryStore(),
    /** Blocking read of the Play Install Referrer string, or null. Called off the main thread. */
    val installReferrer: () -> String? = { null },
    /** "android" for the Android SDK. */
    val platform: String = "android",
    /** Device fields for the fingerprint match (use portraitScreenWidth for screenWidth, B17). */
    val device: () -> DeviceFields,
    val transport: HttpTransport = UrlConnectionTransport(),
    /**
     * Where network work runs. Default runs inline (blocking the caller); on
     * Android pass a background executor so the main thread never blocks.
     */
    val executor: Executor = Executor { it.run() },
    val clock: () -> Long = System::currentTimeMillis,
    /**
     * What the app runs on, sent as `deviceClass` with /v1/resolve, /v1/open and
     * /v1/store-sheet (contract B14): "phone" or "tablet" (anything else is not sent).
     * Default: the smallest-width rule (>= 600 dp = tablet) read from the system
     * configuration; null (not sent) when it can't be read.
     */
    val deviceClass: String? = systemDeviceClass(),
    /**
     * The app's install time in epoch ms (contract B6a), called off the main thread at start:
     * `{ packageManager.getPackageInfo(packageName, 0).firstInstallTime }`. Android Auto Backup
     * restores the "deferred check done" flag after a reinstall; with this the SDK sees the new
     * install and still runs the check. Default null: the flag alone (the old behaviour).
     */
    val installTime: () -> Long? = { null },
    /**
     * The app's version, sent as `appVersion` with every recorded open and install so support can see which
     * build a report came from: `{ packageManager.getPackageInfo(packageName, 0).versionName }`. Read once,
     * off the main thread; trimmed and cut to 64 characters, and left out unless printable ASCII. Default null: not sent.
     */
    val appVersion: () -> String? = { null },
    /**
     * For SDKs built on this one (the Capacitor plugin): the name and version sent as `sdkVersion` instead of this
     * SDK's own, e.g. `"capacitor/0.4.3"` (contract B25), so support can tell a wrapper's app from a native one.
     * Same wire rule as [appVersion]; null or unusable = this SDK's version. Apps leave it unset.
     */
    val sdkVersion: String? = null,
    /**
     * Consent first (contract B31, shared-spec ADR 0015): true = no answer stored yet reads as off, so nothing
     * about the device or the person is sent until the app calls [StraitClient.setEnabled] true after the person
     * agreed (DPDP / GDPR). The answer is kept in [storage]. Default false: on until setEnabled(false).
     */
    val waitForConsent: Boolean = false,
    /**
     * GAP-16: Meta's install referrer, read once on the install's first launch, off the main thread, and sent with it
     * so an install from a Facebook / Instagram ad keeps its source (and, with your Install Referrer Decryption Key
     * saved in Strait, its campaign). Use [metaInstallReferrerReader]. Default: not read.
     */
    val metaInstallReferrer: () -> MetaInstallReferrer? = { null },
)

private const val DEFERRED_FLAG = "strait.deferredChecked"
private const val QUEUE_KEY = "strait.pendingOpens"
private const val TAP_KEY = "strait.lastTap"
private const val INSTALL_TIME_KEY = "strait.installTime"
private const val ENABLED_KEY = "strait.enabled"
private const val INSTALL_TAP_KEY = "strait.installTap"
private const val PUSH_TOKEN_KEY = "strait.pushToken"
/** F43-1 (B30): the link the update gate withheld, `{"url","at","minVersion"}`, delivered after the update (24 h). */
private const val UPDATE_LINK_KEY = "strait.pendingUpdateLink"

/**
 * Strait link client (contract B1-B15). Never throws from link handling.
 * Listeners are called on the thread that resolved the link (the [StraitConfig.executor]).
 */
class StraitClient(private val config: StraitConfig) {
    private val base = config.endpoint.trimEnd('/')
    private val deviceClass: String? = config.deviceClass?.takeIf { it == "phone" || it == "tablet" }
    private val linkHosts: List<String> = normalizeLinkHosts(base, config.linkHosts)
    private val events = ArrayList<LinkEvent>()
    private val listeners = CopyOnWriteArrayList<(LinkEvent) -> Unit>()
    private val startListeners = CopyOnWriteArrayList<(LinkStart) -> Unit>()
    private val tracker = AppStateTracker()
    private val queueLock = Any()
    private val tapLock = Any()
    /** B28: one "came back" check at a time. */
    private val returnLock = Any()
    /** Serialises writes of `strait.pendingUpdateLink` (F43-1, B30). */
    private val updateLinkLock = Any()
    private val flushing = AtomicBoolean(false)
    @Volatile private var stopped = false
    /** Opt-out switch, read from storage once. Nothing stored (or unreadable) = the default: on, or off until consent (B31). */
    @Volatile private var enabled: Boolean? = null
    private val enabledLock = Any()
    /** B27: the [setUserId] value, in memory only (already hashed when it was an email or phone). Guarded by enabledLock. */
    @Volatile private var userId: UserIdField? = null
    /** B29: the last link open reported (direct, or the install's matched deferred open), in memory only. Guarded by enabledLock. */
    private var lastLinkOpen: Pair<String, Long>? = null
    /** The first-launch check was skipped because the SDK was off: setEnabled(true) runs it. */
    private val deferredDue = AtomicBoolean(false)
    /** [StraitConfig.appVersion], read once (on the executor, at the first recorded open). */
    private val appVersion: String? by lazy { wireVersion(runCatching { config.appVersion() }.getOrNull()) }
    /** `sdkVersion` on the wire: a wrapper's own name/version, else `android/`[SDK_VERSION] (B25, shared-spec ADR 0007). */
    private val sdkVersion: String = wireVersion(config.sdkVersion) ?: "android/$SDK_VERSION"
    /** J15: the app's update handler, and whether this launch already asked for an update. */
    @Volatile private var updateHandler: ((AppUpdateInfo) -> Unit)? = null
    private val updatePrompted = AtomicBoolean(false)
    /** The jitter source for the queue backoff (C1); tests pin it. */
    internal var random: () -> Double = Math::random

    /**
     * Handle the launch link (Activity.onCreate intent data, or null), then run
     * the deferred check once per install (B6), then send saved open reports
     * (B14). Work runs on the executor.
     */
    fun start(initialUrl: String?) {
        stopped = false
        val initial = initialUrl?.takeIf { it.isNotBlank() }
        config.executor.execute {
            safely { dropStaleTap() }
            safely {
                // Unreadable storage counts as "already checked": never risk a stale
                // deferred jump on every launch. Write failures are ignored (never throw).
                val flag = runCatching { config.storage.get(DEFERRED_FLAG) }.getOrElse { "1" }
                // B6a: the install time stored with the flag tells restored storage of another install apart.
                val stored = runCatching { config.storage.get(INSTALL_TIME_KEY) }.getOrNull()
                val s = firstLaunchState(flag, stored, runCatching { config.installTime() }.getOrNull()?.toDouble())
                if (s.clearFlag) runCatching { config.storage.set(DEFERRED_FLAG, "") }
                s.storeInstallTime?.let { runCatching { config.storage.set(INSTALL_TIME_KEY, it) } }
                val firstLaunch = s.firstLaunch
                // B28: a new install (or a restored backup of another one) starts without an install tap.
                if (firstLaunch) synchronized(tapLock) { runCatching { config.storage.set(INSTALL_TAP_KEY, "") } }
                // F43-1 (B30): the link the update gate kept, once the app is new enough (within 24 h). Cleared
                // first (a failed clear delivers nothing): one delivery ever. Then the launch link as usual.
                takeKeptUpdateLink()?.let { safely { resolveDirect(it, AppStateAtLink.CLOSED) } }
                if (initial != null) {
                    // Opened by a link on first launch = the user's intent right now: no
                    // deferred check, but this open still counts as the install's first.
                    if (firstLaunch) runCatching { config.storage.set(DEFERRED_FLAG, "1") }
                    resolveDirect(initial, AppStateAtLink.CLOSED, firstLaunch)
                } else if (firstLaunch) {
                    if (isEnabled()) firstCheck()
                    else deferredDue.set(true) // opted out: not marked done, runs when switched back on
                }
            }
            safely { checkReturn() }
            flush()
        }
    }

    /**
     * A URL delivered while the app is running (Activity.onNewIntent). The app
     * state is classified now, at delivery; resolving runs on the executor.
     */
    fun handleUrl(raw: String) {
        if (stopped) return
        val appState = tracker.classify(config.clock())
        config.executor.execute { safely { resolveDirect(raw, appState) } }
    }

    /**
     * The person tapped a push notification that carries a link (contract B32): call this from your
     * notification-tap handler (the Activity the notification's PendingIntent opens) with that link, a Strait
     * short link or any link your app routes, instead of handing it to the OS. It routes like any link
     * ([onLink]) and Strait records the app open with route `push`, joined to the link's tap.
     * [launched]: the tap launched the app (it was closed). Resolving runs on the executor.
     */
    @JvmOverloads
    fun handlePushOpen(url: String, launched: Boolean = false) {
        if (stopped) return
        val appState = if (launched) AppStateAtLink.CLOSED else tracker.classify(config.clock())
        config.executor.execute { safely { resolveDirect(url, appState, push = true) } }
    }

    /**
     * Lifecycle hook (ProcessLifecycleOwner / Activity onResume/onPause).
     * Becoming active also sends saved open reports (on the executor).
     */
    fun onAppState(state: AppLifecycleState, now: Long = config.clock()) {
        if (stopped) return
        tracker.onState(state, now)
        if (state == AppLifecycleState.ACTIVE) config.executor.execute {
            flush()
            safely { checkReturn() }
        }
    }

    /** Every link event, including ones that happened before you subscribed. Returns an unsubscribe. */
    fun onLink(listener: (LinkEvent) -> Unit): () -> Unit {
        val past = synchronized(events) {
            listeners.add(listener)
            events.toList()
        }
        for (e in past) safely { listener(e) }
        return { listeners.remove(listener) }
    }

    /**
     * A link needs a newer app (the minimum set on the dashboard Apps page, compared with [StraitConfig.appVersion]):
     * the link is not sent to [onLink] and this runs instead, for every such link, on the executor. Show
     * the update sheet from here (README "When the app is too old for a link"). null = nothing is shown. The link
     * is kept for a day and delivered on the first [start] after the update (contract B30).
     */
    fun onUpdateRequired(handler: ((AppUpdateInfo) -> Unit)?) {
        updateHandler = handler
    }

    /** A link just arrived and is being resolved (for a loading state). Returns an unsubscribe. */
    fun onLinkStart(listener: (LinkStart) -> Unit): () -> Unit {
        startListeners.add(listener)
        return { startListeners.remove(listener) }
    }

    /**
     * Re-run the deferred check now (blocking; debugging). Doesn't touch the
     * once-per-install flag and sends no openId, so it never adds installs.
     */
    fun checkDeferred(): LinkEvent = runDeferred(record = false)

    /** Send this app's fingerprint to the engine (blocking). Empty object on failure. */
    fun reportFingerprint(): JSONObject = try {
        val body = JSONObject().put("publishableKey", config.publishableKey).put("origin", "app")
        putDevice(body, config.device())
        call("POST", "/v1/debug/fingerprint", body).second
    } catch (_: Exception) {
        JSONObject()
    }

    /**
     * Setup check (contract B23): your key, your endpoint, and whether the link host's
     * `/.well-known/assetlinks.json` lists [packageName] and this build's signing certificate
     * ([certSha256], any case, with or without colons). One GET through the configured transport.
     * Blocking: call it off the main thread, in debug builds only. Never throws. Prints each finding
     * as `[Strait doctor] <severity> <id>: <title>. Fix: <fix>`, the same line as the other Strait SDKs
     * (logcat tag System.out).
     */
    fun doctor(packageName: String? = null, certSha256: List<String> = emptyList()): DoctorReport {
        val file = doctorHost(base)?.let {
            try {
                config.transport.request(base + doctorFilePath(config.platform), "GET", null).let { r -> DoctorFile(r.status, r.body) }
            } catch (_: Exception) {
                DoctorFile(null, null)
            }
        }
        val report = DoctorReport.of(doctorFindings(config.publishableKey, config.endpoint, config.platform, packageName, certSha256, file))
        report.findings.forEach { println("[Strait doctor] ${it.severity} ${it.id}: ${it.title}${if (it.fix.isEmpty()) "" else ". Fix: ${it.fix}"}") }
        return report
    }

    /** Engine's comparison of the app and browser fingerprints on this network (blocking). */
    fun compareFingerprint(): JSONObject = try {
        call("GET", "/v1/debug/fingerprint?publishableKey=${URLEncoder.encode(config.publishableKey, "UTF-8")}", null).second
    } catch (_: Exception) {
        JSONObject()
    }

    /**
     * Conversion / revenue event (blocking). True when accepted. Carries the tap
     * id of the last attributed link open (<=7 days, contract B15) unless you
     * pass [clickId] yourself. Pass your order id as [eventId]: the engine stores
     * each eventId once (else the SDK makes one). False = not accepted now; when the
     * network or the server was the reason, the event is kept and sent later with
     * the open reports (contract B13a).
     */
    @JvmOverloads
    fun trackEvent(
        name: String, value: Double? = null, currency: String? = null, linkId: String? = null, clickId: String? = null,
        eventId: String? = null,
    ): Boolean = if (!isEnabled()) false else try {
        val uid = userId // B27: read when the app calls, so a setUserId during this call never changes this event
        val at = config.clock()
        // B13a: built once (tap id chosen now), with an eventId so a retry is stored once.
        val event = JSONObject()
            .put("type", "event").put("at", at)
            .put("event", name)
            .put("platform", config.platform)
            .put("eventId", eventId?.takeIf { it.isNotEmpty() } ?: newEventId(at))
        if (value != null) event.put("value", value)
        if (currency != null) event.put("currency", currency)
        if (linkId != null) event.put("linkId", linkId)
        val stored = synchronized(tapLock) { runCatching { config.storage.get(TAP_KEY) }.getOrNull() }
        if (staleTap(stored, at)) dropStaleTap() // B18: delete, don't just ignore
        eventClickId(stored, at, clickId)?.let { event.put("clickId", it) }
        uid?.takeIf { isEnabled() }?.let { event.put("userId", it.userId).put("userIdHashed", it.userIdHashed) } // B27: kept if queued
        val status = sendReport(event)
        // The network works: send anything saved earlier, on the executor (never block the caller on the backlog).
        if (shouldRetryReport(status)) enqueue(event) else config.executor.execute { flush() }
        status != null && status in 200..299
    } catch (_: Exception) {
        false
    }

    /**
     * Store sheet (new): open Google Play inside your app for one of your
     * short links, keeping the deep link (the Play Install Referrer carries the
     * link id and this tap's id). Blocking: call off the main thread, then start
     * the Intent on the main thread inside [launcher] if your app needs that.
     * Without the engine (offline, unknown link) it still opens the store when
     * [StoreSheetOptions.androidPackage] is set, but the deep link is not kept.
     */
    fun openStoreSheet(url: String, launcher: StoreLauncher, options: StoreSheetOptions = StoreSheetOptions()): StoreSheetResult {
        var reason: String? = null
        var clickId: String? = null
        var linkId: String? = null
        var referrer: String? = null
        var pkg: String? = options.androidPackage
        try {
            val (res, json) = call("POST", "/v1/store-sheet", JSONObject(StoreSheet.buildBody(config.publishableKey, url, deviceClass)))
            if (res.ok && json.optBoolean("ok", false)) {
                val android = json.optJSONObject("android")
                clickId = str(json, "clickId")
                linkId = str(json, "linkId")
                referrer = android?.let { str(it, "referrer") }
                if (pkg == null) pkg = android?.let { str(it, "package") }
            } else {
                reason = str(json, "reason") ?: "http_${res.status}"
            }
        } catch (_: Exception) {
            reason = "offline"
        }
        if (!StoreSheet.isPackageName(pkg)) {
            return StoreSheetResult(false, "none", clickId, linkId, referrer, "no_package")
        }
        val started = StoreSheet.launch(StoreSheet.plan(pkg!!, referrer, options.callerId, options.inline, options.listing), launcher)
            ?: return StoreSheetResult(false, "none", clickId, linkId, referrer, reason ?: "no_store")
        // Not remembered as this app's tap (B15): the tap belongs to the app being installed.
        return StoreSheetResult(true, started.kind, clickId, linkId, referrer, reason)
    }

    /** Open reports saved while offline, waiting to be sent (blocking; debugging). */
    fun pendingOpenReports(): Int = synchronized(queueLock) { readQueue().size }

    /** Send saved open reports now (blocking; also happens on start and on resume). */
    fun flushOpenReports() = flush()

    /**
     * Opt-out switch for consent flows (default on, kept in [StraitConfig.storage] across launches). Off: no
     * open reports, no events, no deferred matching, nothing remembered; reports saved earlier and the
     * remembered tap are deleted. A link that carries its own destination still reaches onLink; a short
     * link is looked up through /v1/lookup, which records nothing (no tap, no open, no tap id), so it still
     * routes (`reason = "disabled"` only if that lookup fails). Back on: sending
     * resumes, and a first-launch check skipped while off runs now (on the executor).
     * With [StraitConfig.waitForConsent], setEnabled(true) is the consent call (B31).
     */
    fun setEnabled(enabled: Boolean) {
        // B33: read before the switch flips, so the engine can be asked to forget this phone's push token.
        val pushed = if (!enabled && isEnabled()) runCatching { config.storage.get(PUSH_TOKEN_KEY) }.getOrNull() else null
        synchronized(enabledLock) {
            this.enabled = enabled
            if (!enabled) { userId = null; lastLinkOpen = null }
        }
        runCatching { config.storage.set(ENABLED_KEY, if (enabled) "1" else "0") }
        config.executor.execute {
            if (!enabled) {
                if (!pushed.isNullOrEmpty()) safely { forgetPushToken(pushed) }
                // Opting out also deletes what was saved to send later (under the locks, so a write
                // that began before the switch can't put anything back).
                safely { synchronized(queueLock) { writeQueue(emptyList()) } }
                safely { synchronized(tapLock) { runCatching { config.storage.set(TAP_KEY, "") } } }
                // B28: an install that opted out never sends a "came back" note again.
                safely { synchronized(tapLock) { runCatching { config.storage.set(INSTALL_TAP_KEY, "") } } }
                safely { synchronized(updateLinkLock) { runCatching { config.storage.set(UPDATE_LINK_KEY, "") } } }
            } else {
                if (isEnabled() && deferredDue.getAndSet(false)) safely { firstCheck() }
                flush()
            }
        }
    }

    /**
     * Your own user id, after your sign-in (contract B27): later [trackEvent] calls carry it to your app.event
     * webhook, so you can join Strait events to your users. An email or phone number is hashed here (SHA-256,
     * `userIdHashed: true`) and never leaves the device. Kept in memory only: call it again when the app starts
     * with a user already signed in, and `setUserId(null)` on sign-out. An empty, too long (over 128) or
     * control-character id is not sent and clears the previous one. Ignored while off ([setEnabled] false also
     * clears it). Never logged.
     */
    fun setUserId(id: String?) {
        val field = userIdField(id)
        // isEnabled() reads the stored switch if not read yet, so a stored "off" wins.
        synchronized(enabledLock) { userId = if (isEnabled()) field else null }
    }

    /**
     * Uninstall tracking (contract B33, off until your workspace turns it on): pass your app's FCM registration
     * token (`FirebaseMessaging.getInstance().token`) every launch and from `FirebaseMessagingService.onNewToken`.
     * Sent at most once a day or when it changes, with the install's tap, never while off (on the executor).
     * Strait then sends one silent data message a day: check it with [isUninstallCheck] and show nothing for it.
     */
    fun setPushToken(token: String) {
        val t = token.trim()
        if (t.isEmpty() || (config.platform != "android" && config.platform != "ios")) return
        config.executor.execute { safely { sendPushToken(t) } }
    }

    private fun sendPushToken(token: String) {
        if (!isEnabled()) return
        val now = config.clock()
        val due = pushTokenDue(runCatching { config.storage.get(PUSH_TOKEN_KEY) }.getOrNull(), token, now)
        if (!due.send) return
        val body = JSONObject().put("publishableKey", config.publishableKey).put("platform", config.platform).put("token", token)
        due.previousToken?.let { body.put("previousToken", it) }
        installTapClickId(runCatching { config.storage.get(INSTALL_TAP_KEY) }.getOrNull())?.let { body.put("clickId", it) }
        val (res, _) = runCatching { call("POST", "/v1/push-token", putVersions(body)) }.getOrNull() ?: return
        // Kept only after the engine took it (and only while still on); a failure retries at the next call.
        if (res.ok && isEnabled()) runCatching { config.storage.set(PUSH_TOKEN_KEY, pushTokenValue(token, now)) }
    }

    /** B33: switching off asks the engine to delete the push token (once, best effort) and forgets it here. */
    private fun forgetPushToken(stored: String) {
        val token = try { JSONObject(stored).opt("token") as? String } catch (_: Exception) { null }
        if (!token.isNullOrEmpty() && (config.platform == "android" || config.platform == "ios")) {
            val body = JSONObject().put("publishableKey", config.publishableKey).put("platform", config.platform).put("token", token).put("forget", true)
            runCatching { call("POST", "/v1/push-token", body, lookupOnly = true) } // records nothing: allowed while off
        }
        runCatching { config.storage.set(PUSH_TOKEN_KEY, "") }
    }

    /**
     * Contract B29: call it on the screen your router opened for a link, within 30 s of the open, e.g.
     * `strait.screenShown("ProductScreen")`. One note per link open (the first call wins), sent on the executor and
     * saved and retried like an open report. A name is 1 to 64 of letters, digits and `_ . : / -`; anything else
     * sends nothing. Nothing while switched off or waiting for consent. Never throws.
     */
    fun screenShown(name: String) {
        try {
            if (!isEnabled()) return
            val now = config.clock()
            val note = synchronized(enabledLock) {
                val last = lastLinkOpen
                screenNote(name, last?.first, last?.second?.toDouble(), now)?.also { lastLinkOpen = null } // one note per open
            } ?: return
            config.executor.execute {
                safely {
                    val rep = putVersions(JSONObject().put("type", "screen").put("openId", note.openId)
                        .put("kind", "screen").put("screen", note.screen).put("platform", config.platform).put("at", now))
                    // R1 (ADR 0013): its open still being sent: park the note; it goes (or is queued) on the open's answer.
                    val parked = synchronized(inflight) { inflight.containsKey(note.openId).also { if (it) inflight[note.openId] = rep } }
                    if (!parked) sendNote(rep)
                }
            }
        } catch (_: Exception) {
            // never throws
        }
    }

    private fun sendNote(rep: JSONObject) { if (isEnabled() && !queuedBehindOpen(rep)) report(rep) }

    /** B29 R1: opens being sent (until answered, or queued on failure), each with the screen note parked on it (or null). */
    private val inflight = HashMap<String, JSONObject?>()

    /** Run [block] (which reports open [openId]) with the open marked in flight; then send or queue a parked note. */
    private inline fun <T> sendingOpen(openId: String, block: () -> T): T {
        synchronized(inflight) { inflight[openId] = null }
        try {
            return block()
        } finally {
            synchronized(inflight) { inflight.remove(openId) }?.let { safely { sendNote(it) } }
        }
    }

    private fun noteLinkOpen(id: String, at: Long) = synchronized(enabledLock) { if (isEnabled()) lastLinkOpen = id to at }

    /** The opt-out switch's current value (see [setEnabled]). */
    fun isEnabled(): Boolean = enabled ?: synchronized(enabledLock) {
        enabled ?: runCatching { config.storage.get(ENABLED_KEY) }.getOrNull()
            .let { if (it == null) !config.waitForConsent else it != "0" }.also { enabled = it }
    }

    /** Stop handling new URLs and lifecycle changes. Already-emitted events stay replayable. */
    fun stop() {
        stopped = true
    }

    // --- internals ---------------------------------------------------------

    private fun announce(s: LinkStart) {
        for (cb in startListeners) safely { cb(s) }
    }

    private fun emit(e: LinkEvent, reply: JSONObject? = null): LinkEvent {
        // J15: an app older than the workspace's minimum does not get the link; it is asked to update.
        val rule = if (e.matched) replyAppUpdate(reply, "android") else null
        val app = appVersion
        if (rule != null && app != null && isTooOld(app, rule.minVersion)) {
            // L43-2: the hook runs for every withheld link; without one, the console line once per launch.
            val first = updatePrompted.compareAndSet(false, true)
            val info = AppUpdateInfo(app, rule.minVersion, rule.storeUrl, e.rawUrl ?: e.url)
            val hook = updateHandler
            if (hook != null) safely { hook(info) }
            else if (first) println("[Strait] This link needs app version ${info.minVersion} or newer (this is $app); set onUpdateRequired to show the update sheet.")
            // F43-1: kept for a day, delivered on the first start() after the update.
            e.url?.let { safely { keepUpdateLink(it, rule.minVersion) } }
            return e
        }
        val targets = synchronized(events) {
            events.add(e)
            listeners.toList()
        }
        for (cb in targets) safely { cb(e) }
        return e
    }

    /**
     * Every engine call goes through here: while opted out nothing leaves the device, except
     * [lookupOnly] (/v1/lookup: where a short link goes, recorded nowhere, engine ADR 0083).
     */
    private fun call(method: String, path: String, body: JSONObject?, lookupOnly: Boolean = false): Pair<HttpResponse, JSONObject> {
        if (!lookupOnly && !isEnabled()) throw java.io.IOException("disabled")
        val res = config.transport.request("$base$path", method, body?.toString())
        val json = try {
            JSONObject(res.body ?: "")
        } catch (_: Exception) {
            JSONObject()
        }
        return res to json
    }

    // --- remembered tap (B15): the tap id of the last attributed link open,
    // sent with conversion events. An attributed open without a known tap id
    // (short link, fingerprint match) forgets it: the newer touch wins.
    // Storage failures are ignored.
    // B28: [install] = this open is the install's own first open; its tap id is kept once as the install tap.
    private fun noteTap(clickId: String?, at: Long, install: Boolean = false) = synchronized(tapLock) {
        if (!isEnabled()) return@synchronized
        runCatching { config.storage.set(TAP_KEY, if (clickId != null) rememberTap(clickId, at) else "") }
        if (install && clickId != null) runCatching {
            if (config.storage.get(INSTALL_TAP_KEY).isNullOrEmpty()) config.storage.set(INSTALL_TAP_KEY, installTapValue(clickId, at))
        }
    }

    /**
     * B28: the day 1 / 7 / 30 "came back" note. Marked sent before it goes (a failed write sends nothing),
     * one check at a time; then reported like an open (queued and retried on no answer, 429 or 5xx).
     */
    private fun checkReturn() = synchronized(returnLock) {
        if (!isEnabled()) return@synchronized
        val now = config.clock()
        val note = synchronized(tapLock) {
            if (!isEnabled()) return@synchronized null
            val stored = config.storage.get(INSTALL_TAP_KEY)
            val note = returnNote(stored, now.toDouble()) ?: return@synchronized null
            val tap = JSONObject(stored!!)
            val sent = tap.optJSONArray("sent")?.let { a -> (0 until a.length()).mapNotNull { (a.opt(it) as? Number)?.toInt() } }.orEmpty()
            config.storage.set(INSTALL_TAP_KEY, installTapValue(note.clickId, tap.get("at") as Number, sent + note.day))
            note
        } ?: return@synchronized
        if (!isEnabled()) return@synchronized // switched off meanwhile
        report(putVersions(JSONObject().put("type", "return").put("openId", note.openId).put("kind", "return")
            .put("day", note.day).put("clickId", note.clickId).put("platform", config.platform).put("at", now)))
    }

    /** F43-1: save the link the update gate withheld (the newest wins). Checked under the lock: nothing while off. */
    private fun keepUpdateLink(url: String, minVersion: String) = synchronized(updateLinkLock) {
        val value = JSONObject().put("url", url).put("at", config.clock()).put("minVersion", minVersion).toString()
        if (isEnabled()) runCatching { config.storage.set(UPDATE_LINK_KEY, value) }
    }

    /** F43-1: the kept link when it is due now, after clearing it; clears an expired or invalid one. Null while off. */
    private fun takeKeptUpdateLink(): String? = synchronized(updateLinkLock) {
        if (!isEnabled()) return null
        val stored = runCatching { config.storage.get(UPDATE_LINK_KEY) }.getOrNull()
        if (stored.isNullOrEmpty()) return null
        val now = config.clock()
        val due = pendingUpdateLinkDue(stored, appVersion, now)
        if (due == null && keptUpdateLink(stored, now) != null) return null
        val cleared = runCatching { config.storage.set(UPDATE_LINK_KEY, "") }.isSuccess
        if (cleared) due else null
    }

    /** B18: delete an expired remembered tap instead of only ignoring it. Re-read
     *  under the lock so a newer tap written meanwhile is never lost. */
    private fun dropStaleTap() = synchronized(tapLock) {
        runCatching {
            if (staleTap(config.storage.get(TAP_KEY), config.clock())) config.storage.set(TAP_KEY, "")
        }
    }

    // --- open reports (B14): every open is reported once; failures are saved
    // and retried. Queue read-modify-writes hold queueLock (no lost writes).

    private fun readQueue(): List<JSONObject> = try {
        val a = JSONArray(config.storage.get(QUEUE_KEY) ?: "[]")
        // B18: reports saved by an older SDK may hold a full URL; strip it here
        // so the next write leaves no query or fragment on the device.
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.onEach { r ->
            (r.opt("url") as? String)?.let { r.put("url", reportUrl(it)) }
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun writeQueue(q: List<JSONObject>) {
        val a = JSONArray()
        for (r in q) a.put(r)
        runCatching { config.storage.set(QUEUE_KEY, a.toString()) }
    }

    private fun enqueue(report: JSONObject) = synchronized(queueLock) {
        if (isEnabled()) writeQueue(pruneOpenQueue(readQueue() + report, config.clock()) { it.optLong("at") })
    }

    /** B29 R1: an open report (not a screen note or an event) for this openId. */
    private fun isOpenOf(q: JSONObject, openId: String) = !q.has("type") && q.optString("openId") == openId

    /** B29 R1: the note's open is still queued (offline): queue the note behind it instead of sending it ahead. */
    private fun queuedBehindOpen(note: JSONObject): Boolean = synchronized(queueLock) {
        val q = readQueue()
        if (q.none { isOpenOf(it, note.optString("openId")) }) return@synchronized false
        if (isEnabled()) writeQueue(pruneOpenQueue(q + note, config.clock()) { it.optLong("at") })
        true
    }

    // C1: after a 429/5xx the queue waits retryDelayMs (exponential, jittered, at least the
    // Retry-After) before it sends again; any other answer ends the wait. No answer adds none.
    private val backoffLock = Any()
    private var failures = 0
    private var holdUntil = 0L

    /** POST /v1/open (or /v1/event for a saved event, B13a); the HTTP status, or null when there was no answer. */
    private fun sendReport(report: JSONObject): Int? = try {
        val body = JSONObject(report.toString()).put("publishableKey", config.publishableKey)
        val res = if (body.optString("type") == "event") {
            body.remove("type"); body.remove("at")
            call("POST", "/v1/event", body).first
        } else if (body.optString("type") == "return") {
            body.remove("type") // B28: no device class, nothing but the note
            call("POST", "/v1/open", body).first
        } else if (body.optString("type") == "screen") {
            body.remove("type") // B29: no device class, nothing but the note
            call("POST", "/v1/open", body).first
        } else {
            if (deviceClass != null) body.put("deviceClass", deviceClass) // B14: added at send time, never queued
            call("POST", "/v1/open", body).first
        }
        synchronized(backoffLock) {
            if (shouldRetryReport(res.status)) holdUntil = config.clock() + retryDelayMs(++failures, res.retryAfter, random())
            else { failures = 0; holdUntil = 0 }
        }
        res.status
    } catch (_: Exception) {
        null
    }

    /** Report an open now; keep it for retry if it doesn't get through. */
    private fun report(rep: JSONObject) {
        if (shouldRetryReport(sendReport(rep))) enqueue(rep)
        else flush() // the network works: send anything saved earlier
    }

    private fun flush() {
        if (!isEnabled() || !flushing.compareAndSet(false, true)) return
        try {
            if (config.clock() < synchronized(backoffLock) { holdUntil }) return // C1: the server asked us to wait
            synchronized(queueLock) {
                val queue = pruneOpenQueue(readQueue(), config.clock()) { it.optLong("at") }
                val keep = ArrayList<JSONObject>()
                val gone = BooleanArray(queue.size) // sent or ended (4xx): no longer in the queue
                var stop = false
                for ((i, rep) in queue.withIndex()) {
                    // Once one gets no answer, a 429 or a 5xx, keep the rest for later.
                    // B29 R1: a screen note waits while its open is still in the queue (the engine drops a note ahead of it).
                    val waits = rep.optString("type") == "screen" &&
                        queue.indices.any { j -> !gone[j] && isOpenOf(queue[j], rep.optString("openId")) }
                    if (stop || waits) {
                        keep += rep; continue
                    }
                    stop = shouldRetryReport(sendReport(rep))
                    if (stop) keep += rep else gone[i] = true
                }
                writeQueue(keep)
            }
        } catch (_: Exception) {
            /* B10 */
        } finally {
            flushing.set(false)
        }
    }

    private fun openReport(
        id: String, route: String, appState: String, url: String, matched: Boolean, firstLaunch: Boolean, at: Long,
        clickId: String? = null, linkId: String? = null, reason: String? = null,
    ): JSONObject {
        val r = JSONObject()
            .put("openId", id).put("kind", "direct").put("route", route).put("appState", appState)
            .put("platform", config.platform).put("url", reportUrl(url)).put("matched", matched) // B18
            .put("firstLaunch", firstLaunch).put("at", at)
        if (clickId != null) r.put("clickId", clickId)
        if (linkId != null) r.put("linkId", linkId)
        if (reason != null) r.put("reason", reason)
        // Stamped when the open happens and saved with it: a report sent after an app update keeps the
        // build it came from. Reports saved by an older SDK have neither and are sent as they are.
        return putVersions(r)
    }

    private fun resolveDirect(raw: String, appState: String, firstLaunch: Boolean = false, push: Boolean = false): LinkEvent {
        // B32: an open from a push notification keeps the route `push` wherever the OS route would go.
        val linkRoute = if (push) LinkRoute.PUSH else LinkRoute.APP_LINK
        val t0 = config.clock()
        val id = newOpenId(t0)
        announce(LinkStart(id, "direct", appState, raw, t0))
        val c = classifyUrl(raw, linkHosts)
            ?: return emit(LinkEvent(id, "direct", linkRoute, appState, false, reason = "invalid_url",
                rawUrl = raw, ms = config.clock() - t0, at = t0))
        val on = isEnabled()
        if (!c.needsResolve) return sendingOpen(id) {
            if (c.clickId != null && on) noteTap(c.clickId, t0, firstLaunch)
            if (on) noteLinkOpen(id, t0) // B29: before the event, so a screenShown from the listener finds it
            val route = if (push) LinkRoute.PUSH else c.route
            val e = emit(LinkEvent(id, "direct", route, appState, true, rawUrl = raw, url = c.url, path = c.path,
                params = c.params, ms = config.clock() - t0, at = t0))
            // Navigation never waits for the report: it is sent after the event.
            if (on) safely { report(openReport(id, route, appState, c.url!!, true, firstLaunch, t0, clickId = c.clickId)) }
            e
        }
        // Opted out: ask only where the link goes (/v1/lookup records nothing). Key + host + path, no query;
        // no open report, no tap kept, no retry. An engine without it (404) or no network: "disabled".
        fun lookupOnly(): LinkEvent {
            val json = try {
                val body = JSONObject().put("publishableKey", config.publishableKey).put("url", reportUrl(raw).substringBefore('?'))
                call("POST", "/v1/lookup", body, lookupOnly = true).let { (res, j) -> if (res.ok) j else JSONObject() }
            } catch (_: Exception) {
                JSONObject()
            }
            val matched = json.opt("matched") == true
            val dest = destination(if (matched) str(json, "longUrl") else null)
            return emit(LinkEvent(id, "direct", linkRoute, appState, matched,
                reason = if (matched) null else (str(json, "reason") ?: "disabled"), rawUrl = raw, url = dest.url,
                path = dest.path, params = dest.params, linkId = str(json, "linkId"), ms = config.clock() - t0, at = t0), json)
        }
        if (!on) return lookupOnly()
        // The lookup is also the open report (openId); the engine says whether
        // it recorded it, and anything short of that is retried via /v1/open.
        return sendingOpen(id) {
        noteLinkOpen(id, t0)
        try {
            val body = JSONObject()
                .put("publishableKey", config.publishableKey)
                .put("url", reportUrl(raw)) // B18: only host + path (+ utm_source) leave the device
                .put("platform", config.platform)
                .put("openId", id)
                .put("appState", appState)
                .put("firstLaunch", firstLaunch)
                .put("at", t0)
            if (push) body.put("route", LinkRoute.PUSH)
            if (deviceClass != null) body.put("deviceClass", deviceClass)
            val json = call("POST", "/v1/resolve", putVersions(body)).second
            val matched = json.opt("matched") == true
            val reason = if (matched) null else (str(json, "reason") ?: str(json, "error"))
            val linkId = str(json, "linkId")
            val dest = destination(if (matched) str(json, "longUrl") else null)
            if (matched) noteTap(replyClickId(json.opt("clickId")), t0, firstLaunch)
            val e = emit(LinkEvent(id, "direct", linkRoute, appState, matched,
                reason = reason, rawUrl = raw, url = dest.url, path = dest.path, params = dest.params,
                linkId = linkId, ms = config.clock() - t0, at = t0), json)
            if (json.opt("recorded") != true) {
                safely { report(openReport(id, linkRoute, appState, raw, matched, firstLaunch, t0, linkId = linkId, reason = reason)) }
            }
            e
        } catch (_: Exception) {
            // Switched off while the resolve was out (F4): route the way an opted-out tap does.
            if (!isEnabled()) return lookupOnly()
            safely { enqueue(openReport(id, linkRoute, appState, raw, false, firstLaunch, t0, reason = "network")) }
            emit(LinkEvent(id, "direct", linkRoute, appState, false, reason = "network",
                rawUrl = raw, ms = config.clock() - t0, at = t0))
        }
        }
    }

    /**
     * The deferred check. [record] (the once-per-install run) sends the openId so
     * the engine records this first open + install exactly once; the debug
     * re-check sends record:false instead, so the engine adds no install.
     */
    private fun runDeferred(record: Boolean): LinkEvent {
        val t0 = config.clock()
        val id = newOpenId(t0)
        if (!isEnabled()) return LinkEvent(id, "deferred", LinkRoute.FINGERPRINT, AppStateAtLink.CLOSED, false, reason = "disabled", ms = 0, at = t0)
        announce(LinkStart(id, "deferred", AppStateAtLink.CLOSED, null, t0))
        // B26: the raw Play referrer rides on the calls that record the install, so the install keeps its campaign.
        var installReferrer: String? = null
        var metaReferrer: JSONObject? = null
        fun tag(body: JSONObject): JSONObject =
            if (record) putVersions(body.put("openId", id).put("at", t0)).apply {
                installReferrer?.let { put("installReferrer", it) }
                metaReferrer?.let { put("metaInstallReferrer", it) }
            }
            else body.put("record", false)
        // No answer, 429 or 5xx = try again next launch (reported as 'network').
        fun answered(path: String, body: JSONObject): JSONObject {
            val (res, json) = call("POST", path, body)
            if (shouldRetryReport(res.status)) throw java.io.IOException("HTTP ${res.status}")
            return json
        }
        return try {
            if (config.platform == "android") {
                val referrer = try { config.installReferrer() } catch (_: Exception) { null }
                installReferrer = installReferrerField(referrer)
                // GAP-16: only on the call that records the install (never on the record:false re-check).
                if (record) metaReferrer = metaInstallReferrerField(try { config.metaInstallReferrer() } catch (_: Exception) { null })
                val linkId = parseStraitLink(referrer)
                if (linkId != null) {
                    val body = JSONObject()
                        .put("publishableKey", config.publishableKey)
                        .put("linkId", linkId)
                        .put("platform", "android")
                    val clickId = parseStraitClick(referrer)
                    clickId?.let { body.put("clickId", it) }
                    val json = answered("/v1/referrer", tag(body))
                    if (json.opt("matched") == true) {
                        if (record) noteTap(replyClickId(json.opt("clickId"), clickId), t0, install = true)
                        if (record) noteLinkOpen(id, t0) // B29: the install's own link open
                        val dest = destination(str(json, "longUrl"))
                        return emit(LinkEvent(id, "deferred", LinkRoute.INSTALL_REFERRER, AppStateAtLink.CLOSED, true,
                            url = dest.url, path = dest.path, params = dest.params,
                            linkId = str(json, "linkId") ?: linkId, ms = config.clock() - t0, at = t0,
                            referralCode = replyReferralCode(json.opt("referralCode")), match = replyMatch(json.opt("match"))), json)
                    }
                }
            }
            val body = JSONObject().put("publishableKey", config.publishableKey).put("platform", config.platform)
            putDevice(body, config.device())
            val json = answered("/v1/match", tag(body))
            val matched = json.opt("matched") == true
            if (record && matched) noteTap(replyClickId(json.opt("clickId")), t0, install = true)
            if (record && matched) noteLinkOpen(id, t0) // B29: the install's own link open
            val dest = destination(if (matched) str(json, "longUrl") else null)
            emit(LinkEvent(id, "deferred", LinkRoute.FINGERPRINT, AppStateAtLink.CLOSED, matched,
                reason = if (matched) null else "no_match", url = dest.url, path = dest.path, params = dest.params,
                linkId = str(json, "linkId"), ms = config.clock() - t0, at = t0,
                referralCode = if (matched) replyReferralCode(json.opt("referralCode")) else null,
                match = if (matched) replyMatch(json.opt("match")) else null), json)
        } catch (_: Exception) {
            emit(LinkEvent(id, "deferred", LinkRoute.FINGERPRINT, AppStateAtLink.CLOSED, false, reason = "network",
                ms = config.clock() - t0, at = t0))
        }
    }

    /** The once-per-install check; marked done only once the engine answered (offline -> next launch). */
    private fun firstCheck() {
        val e = runDeferred(record = true)
        if (e.reason != "network" && e.reason != "disabled") runCatching { config.storage.set(DEFERRED_FLAG, "1") }
    }

    private class Dest(val url: String? = null, val path: String? = null, val params: Map<String, String>? = null)

    private fun destination(url: String?): Dest {
        if (url == null) return Dest()
        val p = splitUrl(url) ?: return Dest(url)
        return Dest(url, p.path, p.params)
    }

    /** td2-23: on every request that records an open or install (never /v1/lookup or /v1/event). */
    private fun putVersions(body: JSONObject): JSONObject {
        appVersion?.let { body.put("appVersion", it) }
        return body.put("sdkVersion", sdkVersion)
    }

    private fun putDevice(body: JSONObject, d: DeviceFields) {
        body.put("screenWidth", d.screenWidth)
            .put("pixelRatio", d.pixelRatio)
            .put("language", d.language)
            .put("timezone", d.timezone)
    }

    private fun str(json: JSONObject, key: String): String? {
        val v = json.opt(key)
        return if (v is String) v else null
    }

    private inline fun safely(block: () -> Unit) {
        try { block() } catch (_: Exception) { /* B10: never throw from link handling */ }
    }
}
