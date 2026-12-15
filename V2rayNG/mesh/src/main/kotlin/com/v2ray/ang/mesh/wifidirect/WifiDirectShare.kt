package com.v2ray.ang.mesh.wifidirect

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.v2ray.ang.mesh.core.ShareDescriptor
import java.security.SecureRandom

/**
 * Wi-Fi Direct for sharing a working connection with phones nearby.
 *
 * Host: creates a Wi-Fi Direct group (this phone becomes a small Wi-Fi network) and announces a
 * [ShareDescriptor] by DNS-SD. The proxy listens only on the group owner's address, so it is
 * reachable from the group and from nowhere else. The group's WPA2 passphrase is the key:
 * anyone who has it can use the proxy.
 *
 * Client: discovers hosts, joins one, and reports the host's address so the app can route
 * through it. Phones without the app can join the group as a normal Wi-Fi network (QR) and set
 * the HTTP proxy by hand.
 *
 * Callers must hold NEARBY_WIFI_DEVICES (API 33+) or ACCESS_FINE_LOCATION (before 33).
 */
@SuppressLint("MissingPermission")
class WifiDirectShare(private val context: Context, private val listener: Listener) {

    data class HostInfo(val networkName: String, val passphrase: String, val ownerAddress: String)

    data class NearbyHost(val deviceAddress: String, val deviceName: String, val descriptor: ShareDescriptor)

    interface Listener {
        fun onHostStarted(info: HostInfo)
        fun onHostStopped()
        fun onHostFound(host: NearbyHost)
        fun onClientConnected(host: NearbyHost, ownerAddress: String)
        fun onClientDisconnected()
        fun onError(code: String)
    }

    companion object {
        private const val TAG = "WifiDirectShare"
        private const val GROUP_INFO_RETRIES = 10
        private const val REDISCOVER_MS = 30_000L
        private const val HOST_DISCOVERABLE_MS = 60_000L
        private const val KEY_OWN_GROUP = "own_group_name"
    }

    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager?
    private var channel: WifiP2pManager.Channel? = null

    private var hosting = false
    private var hostInfo: HostInfo? = null
    private var serviceInfo: WifiP2pDnsSdServiceInfo? = null

    private var discovering = false
    private var serviceRequest: WifiP2pDnsSdServiceRequest? = null
    private var pendingHost: NearbyHost? = null
    private var connectedHost: NearbyHost? = null
    private var receiverRegistered = false

    val isSupported: Boolean get() = manager != null
    val isHosting: Boolean get() = hosting
    val currentHost: HostInfo? get() = hostInfo
    val connectedTo: NearbyHost? get() = connectedHost

    private fun ensureChannel(): WifiP2pManager.Channel? {
        if (channel == null) channel = manager?.initialize(context, Looper.getMainLooper()) {
            channel = null
        }
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            }
            // System broadcasts still reach a non-exported receiver; nothing else can.
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
        return channel
    }

    private fun action(onFail: (Int) -> Unit = {}, onOk: () -> Unit = {}) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = onOk()
        override fun onFailure(reason: Int) = onFail(reason)
    }

    // ---------------------------------------------------------------- host

    fun startHosting(descriptor: ShareDescriptor) {
        val m = manager ?: return listener.onError("wifi_direct_unsupported")
        val ch = ensureChannel() ?: return listener.onError("wifi_direct_unavailable")
        if (hosting) return
        stopDiscovery()
        hosting = true
        // Removing a group is device-wide. A group may already exist on this phone: replace it
        // only if this app made it. One made by anything else (screen mirroring, a file
        // transfer, another app) is reported and left alone.
        m.requestGroupInfo(ch) { existing ->
            when {
                !hosting -> Unit
                existing == null -> createGroup(descriptor)
                isOwnGroup(existing) -> m.removeGroup(ch, action(
                    onFail = { if (hosting) createGroup(descriptor) },
                    onOk = { main.postDelayed({ if (hosting) createGroup(descriptor) }, 500) }
                ))
                else -> {
                    hosting = false
                    listener.onError("wifi_direct_in_use")
                }
            }
        }
    }

    private val prefs by lazy { context.getSharedPreferences("mesh_wifi_direct", Context.MODE_PRIVATE) }

    /**
     * Network name of the group this app created (a random string). Kept across restarts so a
     * group left behind by a killed process can still be recognised as ours and removed.
     */
    private var ownGroupName: String?
        get() = prefs.getString(KEY_OWN_GROUP, null)
        set(value) {
            val e = prefs.edit()
            if (value == null) e.remove(KEY_OWN_GROUP) else e.putString(KEY_OWN_GROUP, value)
            e.apply()
        }

    private fun isOwnGroup(group: WifiP2pGroup): Boolean =
        group.isGroupOwner && group.networkName != null && group.networkName == ownGroupName

    /** Removes the current group only if this app created it, checked at the moment of removal. */
    private fun removeOwnGroup() {
        val m = manager ?: return
        val ch = channel ?: return
        if (ownGroupName == null) return
        m.requestGroupInfo(ch) { group ->
            when {
                group == null -> ownGroupName = null
                isOwnGroup(group) -> m.removeGroup(ch, action(onOk = { ownGroupName = null }))
            }
        }
    }

    private fun createGroup(descriptor: ShareDescriptor) {
        val m = manager ?: return
        val ch = channel ?: return
        val done = action(
            onFail = { reason ->
                hosting = false
                listener.onError("create_group_failed_$reason")
            },
            onOk = { awaitGroup(descriptor, GROUP_INFO_RETRIES) }
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // By default Android names the network after the phone ("DIRECT-a3-Sara's Galaxy").
            // Use a neutral name and a fresh random password instead.
            val name = neutralNetworkName()
            ownGroupName = name
            val config = WifiP2pConfig.Builder()
                .setNetworkName(name)
                .setPassphrase(randomPassphrase())
                .build()
            m.createGroup(ch, config, done)
        } else {
            m.createGroup(ch, done)
        }
    }

    private val random = SecureRandom()
    private val alphabet = "abcdefghijkmnpqrstuvwxyz23456789"

    private fun randomString(n: Int) = String(CharArray(n) { alphabet[random.nextInt(alphabet.length)] })

    /** Must start with "DIRECT-xy"; the rest says nothing about the phone or the app. */
    private fun neutralNetworkName() = "DIRECT-" + randomString(2) + "-" + randomString(4)

    private fun randomPassphrase() = randomString(12)

    /** The group takes a moment to come up; poll until it reports its name and address. */
    private fun awaitGroup(descriptor: ShareDescriptor, retries: Int) {
        val m = manager ?: return
        val ch = channel ?: return
        if (!hosting) return
        m.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
            m.requestGroupInfo(ch) { group ->
                val owner = info?.groupOwnerAddress?.hostAddress
                if (group != null && group.isGroupOwner && info?.groupFormed == true && owner != null &&
                    !group.passphrase.isNullOrEmpty()
                ) {
                    val hi = HostInfo(group.networkName, group.passphrase, owner)
                    // Before Android 10 the system picks the name; record it as ours here.
                    ownGroupName = group.networkName
                    hostInfo = hi
                    announce(descriptor)
                    listener.onHostStarted(hi)
                } else if (retries > 0) {
                    main.postDelayed({ awaitGroup(descriptor, retries - 1) }, 700)
                } else {
                    stopHosting()
                    listener.onError("group_not_ready")
                }
            }
        }
    }

    private fun announce(descriptor: ShareDescriptor) {
        val m = manager ?: return
        val ch = channel ?: return
        val instance = "s" + Integer.toHexString(SecureRandom().nextInt() and 0xffffff)
        val info = WifiP2pDnsSdServiceInfo.newInstance(instance, ShareDescriptor.SERVICE_TYPE, descriptor.toTxt())
        serviceInfo = info
        m.addLocalService(ch, info, action(onFail = { listener.onError("announce_failed_$it") }))
        keepDiscoverable()
    }

    /** Many phones answer service queries only while they are discovering themselves. */
    private val discoverableTick = object : Runnable {
        override fun run() {
            if (!hosting) return
            val ch = channel ?: return
            manager?.discoverPeers(ch, action())
            main.postDelayed(this, HOST_DISCOVERABLE_MS)
        }
    }

    private fun keepDiscoverable() {
        main.removeCallbacks(discoverableTick)
        main.post(discoverableTick)
    }

    fun stopHosting() {
        val m = manager ?: return
        val ch = channel ?: return
        val wasHosting = hosting || hostInfo != null
        hosting = false
        hostInfo = null
        main.removeCallbacks(discoverableTick)
        serviceInfo?.let { m.removeLocalService(ch, it, action()) }
        serviceInfo = null
        // Nothing of ours is running: touch neither discovery nor any group.
        if (!wasHosting) return
        m.stopPeerDiscovery(ch, action())
        removeOwnGroup()
        listener.onHostStopped()
    }

    // ---------------------------------------------------------------- client

    fun startDiscovery() {
        val m = manager ?: return listener.onError("wifi_direct_unsupported")
        val ch = ensureChannel() ?: return listener.onError("wifi_direct_unavailable")
        if (hosting || discovering) return
        discovering = true
        // A group of ours left behind by a killed process would stop this phone joining anyone.
        removeOwnGroup()
        m.setDnsSdResponseListeners(ch,
            { _, _, _ -> },
            { fullDomain, txt, device: WifiP2pDevice ->
                if (fullDomain != null && fullDomain.contains(ShareDescriptor.SERVICE_TYPE)) {
                    ShareDescriptor.fromTxt(txt ?: emptyMap())?.let { d ->
                        listener.onHostFound(NearbyHost(device.deviceAddress, device.deviceName ?: "", d))
                    }
                }
            })
        val req = WifiP2pDnsSdServiceRequest.newInstance()
        serviceRequest = req
        m.addServiceRequest(ch, req, action(
            onFail = { listener.onError("service_request_failed_$it") },
            onOk = { main.post(rediscoverTick) }
        ))
    }

    /** Service discovery stops by itself after a couple of minutes; restart it while wanted. */
    private val rediscoverTick = object : Runnable {
        override fun run() {
            if (!discovering) return
            val ch = channel ?: return
            manager?.discoverServices(ch, action(onFail = { reason ->
                // BUSY is common while another P2P operation runs; the next tick retries.
                if (reason != WifiP2pManager.BUSY) Log.w(TAG, "discoverServices failed $reason")
            }))
            main.postDelayed(this, REDISCOVER_MS)
        }
    }

    fun stopDiscovery() {
        val m = manager ?: return
        val ch = channel ?: return
        discovering = false
        main.removeCallbacks(rediscoverTick)
        serviceRequest?.let { m.removeServiceRequest(ch, it, action()) }
        serviceRequest = null
    }

    fun connect(host: NearbyHost) {
        val m = manager ?: return listener.onError("wifi_direct_unsupported")
        val ch = ensureChannel() ?: return listener.onError("wifi_direct_unavailable")
        val config = WifiP2pConfig().apply {
            deviceAddress = host.deviceAddress
            wps.setup = WpsInfo.PBC
            // Ask to be the client: the sharing phone must stay group owner.
            groupOwnerIntent = 0
        }
        pendingHost = host
        m.connect(ch, config, action(onFail = { reason ->
            pendingHost = null
            listener.onError("connect_failed_$reason")
        }))
        // Completion arrives as WIFI_P2P_CONNECTION_CHANGED_ACTION.
    }

    fun disconnect() {
        val m = manager ?: return
        val ch = channel ?: return
        val wasPending = pendingHost != null
        val wasConnected = connectedHost != null
        pendingHost = null
        // Only undo what this app started: a join in progress, or the group it joined.
        if (wasPending) {
            // If the join completed a moment ago there is nothing left to cancel; leave that group.
            m.cancelConnect(ch, action(onFail = { m.removeGroup(ch, action()) }))
        }
        if (wasConnected) {
            m.removeGroup(ch, action())
            connectedHost = null
            listener.onClientDisconnected()
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        if (hosting || hostInfo != null) stopHosting()
                        listener.onError("wifi_off")
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> onConnectionChanged()
            }
        }
    }

    private fun onConnectionChanged() {
        val m = manager ?: return
        val ch = channel ?: return
        m.requestConnectionInfo(ch) { info ->
            val formed = info?.groupFormed == true
            when {
                formed && !info!!.isGroupOwner && pendingHost != null -> {
                    val host = pendingHost!!
                    pendingHost = null
                    connectedHost = host
                    val owner = info.groupOwnerAddress?.hostAddress
                    if (owner != null) listener.onClientConnected(host, owner) else listener.onError("no_owner_address")
                }
                !formed && connectedHost != null -> {
                    connectedHost = null
                    listener.onClientDisconnected()
                }
                !formed && hostInfo != null -> {
                    // Our group went away underneath us (Wi-Fi turned off, system reclaimed it).
                    stopHosting()
                }
            }
        }
    }

    fun release() {
        stopDiscovery()
        if (hosting || hostInfo != null) stopHosting()
        if (connectedHost != null || pendingHost != null) disconnect()
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) { }
            receiverRegistered = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) channel?.close()
        channel = null
    }
}
