package com.v2ray.ang.mesh

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.v2ray.ang.mesh.ble.BleMesh
import com.v2ray.ang.mesh.core.MeshPacket
import com.v2ray.ang.mesh.core.MessageStore
import com.v2ray.ang.mesh.core.ShareDescriptor
import com.v2ray.ang.mesh.core.SignedBundle
import com.v2ray.ang.mesh.core.TrustAnchors
import com.v2ray.ang.mesh.wifidirect.WifiDirectShare
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One place that runs the nearby features and tells the app what changed.
 *
 * - Share: Wi-Fi Direct group + proxy on the group address (the app adds the inbounds).
 * - Find: discover a sharing phone, join it, and route through it (the app makes the profile).
 * - Relay: Bluetooth flood that carries only bundles signed by a pinned server key. Phones never
 *   sign; they verify, apply and pass on. Anything else is dropped and not relayed.
 *
 * All calls and callbacks are on the main thread.
 */
// Holds only the application context, which lives as long as the process.
@SuppressLint("StaticFieldLeak")
object MeshController {

    data class BundleInfo(val createdAtSec: Long, val validUntilSec: Long, val linkCount: Int, val opaque: Boolean)

    data class State(
        val wifiDirectSupported: Boolean = false,
        val sharing: WifiDirectShare.HostInfo? = null,
        val shareStarting: Boolean = false,
        val finding: Boolean = false,
        val nearby: List<WifiDirectShare.NearbyHost> = emptyList(),
        val connecting: WifiDirectShare.NearbyHost? = null,
        val connectedTo: WifiDirectShare.NearbyHost? = null,
        val relayAvailable: Boolean = false,
        val relayOn: Boolean = false,
        val ble: BleMesh.Status? = null,
        val latestBundle: BundleInfo? = null,
        val lastError: String? = null
    ) {
        val anyActive: Boolean get() = sharing != null || shareStarting || connectedTo != null || relayOn
    }

    /** What the app does in response. Called on the main thread. */
    interface AppHooks {
        /** Sharing started (address of the group) or stopped (null): add/remove inbounds, restart the core. */
        fun onSharingChanged(ownerAddress: String?)

        /** Joined a sharing phone: make a SOCKS profile for ownerAddress:socksPort and connect. */
        fun onJoined(host: WifiDirectShare.NearbyHost, ownerAddress: String)

        /** Left the sharing phone: switch back or stop. */
        fun onLeft()

        /** A newer verified bundle: apply it and persist its bytes and its createdAt date. */
        fun onVerifiedBundle(bundle: SignedBundle, encoded: ByteArray)
    }

    interface Listener {
        fun onMeshState(state: State)
    }

    private const val TAG = "MeshController"
    const val MESH_SOCKS_PORT = 10848
    const val MESH_HTTP_PORT = 10849

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    private lateinit var appContext: Context
    private lateinit var hooks: AppHooks
    private var anchors = TrustAnchors(emptyList())
    @Volatile
    private var latestCreatedAt = 0L
    private var initialized = false

    // Up to 30 days old: bundles carry their own expiry, which is checked on every accept.
    private val store = MessageStore(maxMessages = 50, maxAgeSec = SignedBundle.MAX_VALIDITY_SEC)
    private var ble: BleMesh? = null
    private var wifi: WifiDirectShare? = null

    @Volatile
    var state = State()
        private set

    /**
     * [lastAppliedCreatedAt] is the date of the newest bundle ever applied, persisted by the app.
     * It is kept apart from [savedBundle] so that an expired saved bundle still blocks replays of
     * anything older.
     */
    fun init(
        context: Context, trustedKeysDer: List<ByteArray>, appHooks: AppHooks,
        savedBundle: ByteArray?, lastAppliedCreatedAt: Long
    ) {
        if (initialized) return
        appContext = context.applicationContext
        hooks = appHooks
        latestCreatedAt = lastAppliedCreatedAt
        anchors = try {
            TrustAnchors(trustedKeysDer)
        } catch (e: Exception) {
            Log.w(TAG, "bad pinned key; relay disabled", e)
            TrustAnchors(emptyList())
        }
        wifi = WifiDirectShare(appContext, wifiListener)
        initialized = true
        update { it.copy(wifiDirectSupported = wifi?.isSupported == true, relayAvailable = !anchors.isEmpty) }
        // Re-seed the last applied bundle so this phone keeps relaying it after a restart.
        savedBundle?.let { offerBundle(it, apply = false) }
    }

    fun addListener(l: Listener) {
        listeners.add(l)
        l.onMeshState(state)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    private fun update(change: (State) -> State) {
        state = change(state)
        val s = state
        listeners.forEach { it.onMeshState(s) }
        MeshService.sync(appContext, s)
    }

    private fun error(code: String) = update { it.copy(lastError = code) }

    fun clearError() = update { it.copy(lastError = null) }

    // ---------------------------------------------------------------- share (host)

    fun startSharing(label: String) {
        val w = wifi ?: return
        if (state.connectedTo != null) leave()
        stopFinding()
        update { it.copy(shareStarting = true, lastError = null) }
        w.startHosting(ShareDescriptor(MESH_SOCKS_PORT, MESH_HTTP_PORT, label))
    }

    fun stopSharing() {
        wifi?.stopHosting()
        update { it.copy(shareStarting = false) }
    }

    // ---------------------------------------------------------------- find and join (client)

    fun startFinding() {
        val w = wifi ?: return
        if (state.sharing != null || state.shareStarting) return
        update { it.copy(finding = true, nearby = emptyList(), lastError = null) }
        w.startDiscovery()
    }

    fun stopFinding() {
        wifi?.stopDiscovery()
        update { it.copy(finding = false) }
    }

    fun join(host: WifiDirectShare.NearbyHost) {
        update { it.copy(connecting = host, lastError = null) }
        wifi?.connect(host)
    }

    fun leave() {
        wifi?.disconnect()
        update { it.copy(connecting = null) }
    }

    private val wifiListener = object : WifiDirectShare.Listener {
        override fun onHostStarted(info: WifiDirectShare.HostInfo) {
            update { it.copy(sharing = info, shareStarting = false) }
            hooks.onSharingChanged(info.ownerAddress)
        }

        override fun onHostStopped() {
            update { it.copy(sharing = null, shareStarting = false) }
            hooks.onSharingChanged(null)
        }

        override fun onHostFound(host: WifiDirectShare.NearbyHost) {
            update { s -> s.copy(nearby = (s.nearby.filter { it.deviceAddress != host.deviceAddress } + host)) }
        }

        override fun onClientConnected(host: WifiDirectShare.NearbyHost, ownerAddress: String) {
            stopFinding()
            update { it.copy(connecting = null, connectedTo = host) }
            hooks.onJoined(host, ownerAddress)
        }

        override fun onClientDisconnected() {
            val was = state.connectedTo != null
            update { it.copy(connecting = null, connectedTo = null) }
            if (was) hooks.onLeft()
        }

        override fun onError(code: String) {
            update { it.copy(shareStarting = false, connecting = null, lastError = code) }
        }
    }

    // ---------------------------------------------------------------- relay (Bluetooth)

    fun startRelay(): Boolean {
        if (anchors.isEmpty) {
            error("no_trusted_key")
            return false
        }
        if (ble?.isRunning == true) return true
        val b = BleMesh(
            appContext, store,
            accept = { p -> acceptFromMesh(p) },
            onPacket = { p -> main.post { onRelayedBundle(p) } },
            onStatus = { st -> main.post { update { it.copy(ble = st) } } }
        )
        ble = b
        val ok = b.start()
        update { it.copy(relayOn = ok, lastError = if (ok) null else "bluetooth_off") }
        return ok
    }

    fun stopRelay() {
        ble?.stop()
        ble = null
        update { it.copy(relayOn = false, ble = null) }
    }

    private fun nowSec() = System.currentTimeMillis() / 1000

    /** Runs on the Bluetooth thread, before anything is stored or relayed. */
    private fun acceptFromMesh(p: MeshPacket): Boolean {
        val b = SignedBundle.fromPacket(p, anchors, nowSec()) ?: return false
        // Never relay something older than what we already applied.
        return b.createdAtSec >= latestCreatedAt
    }

    private fun onRelayedBundle(p: MeshPacket) {
        val b = SignedBundle.fromPacket(p, anchors, nowSec()) ?: return
        apply(b, p.payload)
    }

    /**
     * Offers bundle bytes from the server or from storage. Verifies them, applies them when newer
     * than what we have ([apply]), and puts them into the flood either way.
     */
    fun offerBundle(encoded: ByteArray, apply: Boolean = true): SignedBundle.Verdict {
        val b = try {
            SignedBundle.decode(encoded)
        } catch (e: Exception) {
            return SignedBundle.Verdict.BAD_SIGNATURE
        }
        val v = b.verify(anchors, nowSec())
        if (v != SignedBundle.Verdict.OK) return v
        if (apply) apply(b, encoded) else noteLatest(b)
        if (b.createdAtSec >= latestCreatedAt) {
            val p = b.toPacket()
            val running = ble
            if (running != null) running.publish(p) else store.offer(p, fromNetwork = false)
        }
        return v
    }

    private fun noteLatest(b: SignedBundle) {
        if (b.createdAtSec < latestCreatedAt) return
        latestCreatedAt = b.createdAtSec
        // Stop relaying anything older than the bundle we now hold.
        store.retain { it.type != MeshPacket.TYPE_SIGNED_BUNDLE || it.createdAtSec >= latestCreatedAt }
        update {
            it.copy(latestBundle = BundleInfo(b.createdAtSec, b.validUntilSec, b.links.size,
                b.contentType == SignedBundle.CONTENT_OPAQUE))
        }
    }

    private fun apply(b: SignedBundle, encoded: ByteArray) {
        // Never apply a bundle that is not newer than the newest one ever applied.
        if (latestCreatedAt != 0L && b.createdAtSec <= latestCreatedAt) return
        noteLatest(b)
        try {
            hooks.onVerifiedBundle(b, encoded)
        } catch (e: Exception) {
            Log.w(TAG, "applying bundle failed", e)
        }
    }

    /**
     * Fetches the signed bundle from the update URL. Blocking: call off the main thread.
     * [httpProxyPort] routes the request through the app's own local proxy while it is connected,
     * because the VPN does not carry the app's own traffic.
     */
    fun fetchBundle(url: String, httpProxyPort: Int?): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            val proxy = if (httpProxyPort != null) Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpProxyPort)) else Proxy.NO_PROXY
            conn = URL(url).openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            if (conn.responseCode != 200) return null
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 64 * 1024) return null
                }
                out.toByteArray()
            }
            android.util.Base64.decode(String(bytes, Charsets.US_ASCII).trim(), android.util.Base64.DEFAULT)
        } catch (e: Exception) {
            Log.w(TAG, "fetch failed: ${e.javaClass.simpleName}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun stopAll() {
        stopRelay()
        stopFinding()
        if (state.connectedTo != null) leave()
        stopSharing()
    }
}
