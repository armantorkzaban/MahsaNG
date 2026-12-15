package com.v2ray.ang.nearby

import android.app.ActivityManager
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.tencent.mmkv.MMKV
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.EConfigType
import com.v2ray.ang.dto.ServerConfig
import com.v2ray.ang.dto.SubscriptionItem
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.mesh.MeshController
import com.v2ray.ang.mesh.MeshService
import com.v2ray.ang.mesh.core.SignedBundle
import com.v2ray.ang.mesh.wifidirect.WifiDirectShare
import com.v2ray.ang.service.V2RayServiceManager
import com.v2ray.ang.util.AngConfigManager
import com.v2ray.ang.util.MessageUtil
import com.v2ray.ang.util.MmkvManager
import com.v2ray.ang.util.Utils
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Connects the nearby features (module :mesh) to the app:
 * - sharing adds two inbounds on the Wi-Fi Direct group address (read by the core process);
 * - joining a sharer makes and selects a SOCKS profile for it;
 * - a verified server bundle replaces the configs in the "Nearby" group.
 */
object NearbyIntegration : MeshController.AppHooks {
    private const val TAG = "NearbyIntegration"

    /** Group that holds configs from signed bundles. */
    const val SUBID_SIGNED = "nearby-signed"

    /** Group that holds the profile for a joined sharing phone. */
    const val SUBID_JOINED = "nearby-joined"

    // In settingsStorage (multi-process MMKV): the core runs in another process and reads these.
    const val KEY_SHARE_ADDRESS = "pref_nearby_share_address"
    const val KEY_SHARE_DIRECT = "pref_nearby_share_direct"
    private const val KEY_BUNDLE = "nearby_bundle_b64"
    private const val KEY_BUNDLE_CREATED = "nearby_bundle_created"
    private const val KEY_SELECTED_BEFORE_JOIN = "nearby_selected_before_join"

    const val TAG_IN_SOCKS = "nearby-socks"
    const val TAG_IN_HTTP = "nearby-http"

    private val settingsStorage by lazy { MMKV.mmkvWithID(MmkvManager.ID_SETTING, MMKV.MULTI_PROCESS_MODE) }
    private val mainStorage by lazy { MMKV.mmkvWithID(MmkvManager.ID_MAIN, MMKV.MULTI_PROCESS_MODE) }
    private val subStorage by lazy { MMKV.mmkvWithID(MmkvManager.ID_SUB, MMKV.MULTI_PROCESS_MODE) }

    private lateinit var app: Application
    private val main = Handler(Looper.getMainLooper())

    /** Whether the core runs, as last reported by the service process. */
    @Volatile
    var coreRunning = false
        private set

    /** Hands an opaque bundle to the client's own decoder (e.g. an encrypted config format). */
    var opaqueBundleHandler: ((ByteArray) -> Unit)? = null

    /** Call from Application.onCreate. Only the main process runs the nearby features. */
    fun init(application: Application) {
        if (!isMainProcess(application)) return
        app = application
        // Sharing does not survive a restart of the app; never let the core bind a stale address.
        settingsStorage?.remove(KEY_SHARE_ADDRESS)

        MeshService.notificationIcon = R.drawable.ic_stat_name
        MeshService.openActivity = NearbyActivity::class.java

        val keys = application.resources.getStringArray(com.v2ray.ang.mesh.R.array.mesh_trusted_keys)
            .mapNotNull { k ->
                try {
                    Base64.decode(k.trim(), Base64.DEFAULT)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "ignoring malformed pinned key")
                    null
                }
            }
        val saved = settingsStorage?.decodeString(KEY_BUNDLE)?.let {
            try {
                Base64.decode(it, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        MeshController.init(application, keys, this, saved, settingsStorage?.decodeLong(KEY_BUNDLE_CREATED, 0L) ?: 0L)

        ContextCompat.registerReceiver(
            application, coreStateReceiver, IntentFilter(AppConfig.BROADCAST_ACTION_ACTIVITY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        MessageUtil.sendMsg2Service(application, AppConfig.MSG_REGISTER_CLIENT, "")
    }

    private fun isMainProcess(context: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.runningAppProcesses?.firstOrNull { it.pid == Process.myPid() }?.processName
        }
        return name == null || name == context.packageName
    }

    private val coreStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_STATE_RUNNING, AppConfig.MSG_STATE_START_SUCCESS -> coreRunning = true
                AppConfig.MSG_STATE_NOT_RUNNING, AppConfig.MSG_STATE_STOP_SUCCESS -> coreRunning = false
            }
        }
    }

    /** Restarts the core so it picks up changed inbounds or a new profile. No-op when stopped. */
    fun restartCoreIfRunning() {
        if (!coreRunning) return
        Utils.stopVService(app)
        main.postDelayed({ V2RayServiceManager.startV2Ray(app) }, 700)
    }

    // ---------------------------------------------------------------- hooks from MeshController

    override fun onSharingChanged(ownerAddress: String?) {
        if (ownerAddress == null) settingsStorage?.remove(KEY_SHARE_ADDRESS)
        else settingsStorage?.encode(KEY_SHARE_ADDRESS, ownerAddress)
        restartCoreIfRunning()
    }

    override fun onJoined(host: WifiDirectShare.NearbyHost, ownerAddress: String) {
        val config = ServerConfig.create(EConfigType.SOCKS)
        config.subscriptionId = SUBID_JOINED
        config.remarks = app.getString(R.string.nearby_joined_profile_name,
            host.descriptor.label.ifBlank { host.deviceAddress.takeLast(5) })
        config.outboundBean?.settings?.servers?.get(0)?.let { s ->
            s.address = ownerAddress
            s.port = host.descriptor.socksPort
            s.users = null // the group's WPA2 password is the gate; the proxy needs no login
        }
        // One joined profile at a time.
        MmkvManager.removeServerViaSubid(SUBID_JOINED)
        val before = mainStorage?.decodeString(MmkvManager.KEY_SELECTED_SERVER)
        if (!before.isNullOrEmpty()) settingsStorage?.encode(KEY_SELECTED_BEFORE_JOIN, before)
        val guid = MmkvManager.encodeServerConfig("", config)
        mainStorage?.encode(MmkvManager.KEY_SELECTED_SERVER, guid)
        restartCoreIfRunning()
    }

    override fun onLeft() {
        val joinedSelected = MmkvManager.decodeServerConfig(
            mainStorage?.decodeString(MmkvManager.KEY_SELECTED_SERVER) ?: ""
        )?.subscriptionId == SUBID_JOINED
        MmkvManager.removeServerViaSubid(SUBID_JOINED)
        val before = settingsStorage?.decodeString(KEY_SELECTED_BEFORE_JOIN)
        settingsStorage?.remove(KEY_SELECTED_BEFORE_JOIN)
        if (joinedSelected) {
            if (!before.isNullOrEmpty() && MmkvManager.decodeServerConfig(before) != null) {
                mainStorage?.encode(MmkvManager.KEY_SELECTED_SERVER, before)
                restartCoreIfRunning()
            } else if (coreRunning) {
                // Nothing to fall back to: the joined phone is gone, so stop rather than leak.
                Utils.stopVService(app)
            }
        }
    }

    override fun onVerifiedBundle(bundle: SignedBundle, encoded: ByteArray) {
        settingsStorage?.encode(KEY_BUNDLE, Base64.encodeToString(encoded, Base64.NO_WRAP))
        settingsStorage?.encode(KEY_BUNDLE_CREATED, bundle.createdAtSec)
        when (bundle.contentType) {
            SignedBundle.CONTENT_LINKS -> {
                ensureSignedGroup()
                // append = false replaces the group's configs and keeps the selection if it survives.
                val n = AngConfigManager.importBatchConfig(bundle.links.joinToString("\n"), SUBID_SIGNED, false)
                Log.i(TAG, "applied signed bundle: $n configs")
            }
            SignedBundle.CONTENT_OPAQUE -> opaqueBundleHandler?.invoke(bundle.content)
        }
    }

    private fun ensureSignedGroup() {
        if (subStorage?.containsKey(SUBID_SIGNED) == true) return
        // No URL: the normal subscription update skips it; only signed bundles fill this group.
        val item = SubscriptionItem(remarks = app.getString(R.string.nearby_signed_group_name), url = "")
        subStorage?.encode(SUBID_SIGNED, Gson().toJson(item))
    }

    // ---------------------------------------------------------------- server fetch

    /** Blocking. Fetches the signed bundle and offers it to the mesh. */
    fun fetchFromServer(): SignedBundle.Verdict? {
        val url = app.getString(com.v2ray.ang.mesh.R.string.mesh_bundle_url)
        if (url.isBlank()) return null
        // The VPN does not carry this app's own traffic: go through the local HTTP proxy when connected.
        val httpPort = if (coreRunning) {
            Utils.parseInt(settingsStorage?.decodeString(AppConfig.PREF_HTTP_PORT), AppConfig.PORT_HTTP.toInt())
        } else null
        val bytes = MeshController.fetchBundle(url, httpPort) ?: return null
        var verdict: SignedBundle.Verdict? = null
        val done = Object()
        main.post {
            verdict = MeshController.offerBundle(bytes)
            synchronized(done) { done.notifyAll() }
        }
        synchronized(done) { if (verdict == null) done.wait(5_000) }
        return verdict
    }

    // ---------------------------------------------------------------- core config (core process)

    /**
     * Adds the sharing inbounds while sharing is on. Runs in the core process when it builds its
     * config. They listen only on the Wi-Fi Direct group address, never on 0.0.0.0, and only if
     * that address really is on this phone right now (a stale address would stop the core).
     */
    fun addShareInbounds(v2rayConfig: V2rayConfig, storage: MMKV?) {
        val address = storage?.decodeString(KEY_SHARE_ADDRESS)
        if (address.isNullOrBlank() || !isLocalAddress(address)) return
        val sniffing = V2rayConfig.InboundBean.SniffingBean(true, arrayListOf("http", "tls"))
        v2rayConfig.inbounds.add(
            V2rayConfig.InboundBean(
                tag = TAG_IN_SOCKS,
                port = MeshController.MESH_SOCKS_PORT,
                protocol = "socks",
                listen = address,
                // ip: the address SOCKS clients are told to send UDP to.
                settings = mapOf("auth" to "noauth", "udp" to true, "ip" to address, "userLevel" to 8),
                sniffing = sniffing
            )
        )
        v2rayConfig.inbounds.add(
            V2rayConfig.InboundBean(
                tag = TAG_IN_HTTP,
                port = MeshController.MESH_HTTP_PORT,
                protocol = "http",
                listen = address,
                settings = mapOf("userLevel" to 8),
                sniffing = sniffing
            )
        )
    }

    /**
     * With "share directly" on, shared traffic leaves through this phone's own internet (for
     * example Starlink) instead of the selected server. First rule, so it wins.
     */
    fun addShareRouting(v2rayConfig: V2rayConfig, storage: MMKV?) {
        if (storage?.decodeString(KEY_SHARE_ADDRESS).isNullOrBlank()) return
        if (storage?.decodeBool(KEY_SHARE_DIRECT, false) != true) return
        v2rayConfig.routing.rules.add(
            0,
            V2rayConfig.RoutingBean.RulesBean(
                type = "field",
                inboundTag = listOf(TAG_IN_SOCKS, TAG_IN_HTTP),
                outboundTag = AppConfig.TAG_DIRECT
            )
        )
    }

    private fun isLocalAddress(address: String): Boolean = try {
        val target = InetAddress.getByName(address)
        NetworkInterface.getNetworkInterfaces()?.toList()?.any { nif ->
            nif.inetAddresses.toList().any { it == target }
        } == true
    } catch (e: Exception) {
        false
    }
}
