package com.v2ray.ang.nearby

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.tencent.mmkv.MMKV
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.databinding.ActivityNearbyBinding
import com.v2ray.ang.mesh.MeshController
import com.v2ray.ang.mesh.core.ShareDescriptor
import com.v2ray.ang.mesh.core.SignedBundle
import com.v2ray.ang.mesh.wifidirect.WifiDirectShare
import com.v2ray.ang.service.V2RayServiceManager
import com.v2ray.ang.ui.BaseActivity
import com.v2ray.ang.util.MmkvManager
import com.v2ray.ang.util.QRCodeDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

/** Share this phone's connection, use a nearby phone's connection, and relay signed config updates. */
class NearbyActivity : BaseActivity(), MeshController.Listener {

    private val binding by lazy { ActivityNearbyBinding.inflate(layoutInflater) }
    private val settingsStorage by lazy { MMKV.mmkvWithID(MmkvManager.ID_SETTING, MMKV.MULTI_PROCESS_MODE) }

    private var qrForNetwork: String? = null
    private var pendingAction: (() -> Unit)? = null
    private var pendingRequired: List<String> = emptyList()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val action = pendingAction
            pendingAction = null
            if (pendingRequired.all { granted(it) }) {
                action?.invoke()
            } else {
                showError(getString(R.string.nearby_error_permission))
                render(MeshController.state)
            }
        }

    private val enableBluetooth =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (bluetoothOn()) MeshController.startRelay() else {
                showError(getString(R.string.nearby_error_bluetooth_off))
                render(MeshController.state)
            }
        }

    private val requestVpn =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startCoreNow()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        title = getString(R.string.nearby_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        binding.checkShareDirect.isChecked =
            settingsStorage?.decodeBool(NearbyIntegration.KEY_SHARE_DIRECT, false) == true
        binding.checkShareDirect.setOnCheckedChangeListener { _, checked ->
            settingsStorage?.encode(NearbyIntegration.KEY_SHARE_DIRECT, checked)
            if (MeshController.state.sharing != null) NearbyIntegration.restartCoreIfRunning()
        }
        binding.switchShare.setOnCheckedChangeListener(shareListener)
        binding.switchRelay.setOnCheckedChangeListener(relayListener)

        binding.btnFind.setOnClickListener {
            if (MeshController.state.finding) MeshController.stopFinding()
            else withPermissions(wifiPermissions()) { MeshController.startFinding() }
        }
        binding.btnLeave.setOnClickListener { MeshController.leave() }
        binding.btnShareConnect.setOnClickListener { startCore() }
        binding.btnJoinConnect.setOnClickListener { startCore() }

        val url = getString(com.v2ray.ang.mesh.R.string.mesh_bundle_url)
        binding.btnCheckServer.visibility = if (url.isBlank()) View.GONE else View.VISIBLE
        binding.btnCheckServer.setOnClickListener { checkServer() }
    }

    override fun onStart() {
        super.onStart()
        MeshController.addListener(this)
    }

    override fun onStop() {
        MeshController.removeListener(this)
        super.onStop()
    }

    override fun onMeshState(state: MeshController.State) {
        runOnUiThread { render(state) }
    }

    // ---------------------------------------------------------------- actions

    private val shareListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        if (checked) withPermissions(wifiPermissions()) { MeshController.startSharing("") }
        else MeshController.stopSharing()
    }

    private val relayListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        if (!checked) {
            MeshController.stopRelay()
            return@OnCheckedChangeListener
        }
        withPermissions(bluetoothPermissions()) {
            if (bluetoothOn()) MeshController.startRelay()
            else enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
    }

    private fun startCore() {
        val vpnMode = (settingsStorage?.decodeString(AppConfig.PREF_MODE) ?: "VPN") == "VPN"
        val prepare = if (vpnMode) VpnService.prepare(this) else null
        if (prepare != null) requestVpn.launch(prepare) else startCoreNow()
    }

    private fun startCoreNow() {
        V2RayServiceManager.startV2Ray(this)
        // The running state arrives by broadcast; refresh once it has had time to start.
        binding.root.postDelayed({ render(MeshController.state) }, 1500)
    }

    private fun checkServer() {
        binding.btnCheckServer.isEnabled = false
        lifecycleScope.launch {
            val verdict = withContext(Dispatchers.IO) { NearbyIntegration.fetchFromServer() }
            binding.btnCheckServer.isEnabled = true
            val msg = when (verdict) {
                null -> getString(R.string.nearby_server_unreachable)
                SignedBundle.Verdict.OK -> getString(R.string.nearby_server_verified)
                else -> getString(R.string.nearby_server_rejected, verdict.name)
            }
            Toast.makeText(this@NearbyActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- permissions

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun wifiPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 33) listOf("android.permission.NEARBY_WIFI_DEVICES")
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun bluetoothPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 31) listOf(
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.BLUETOOTH_CONNECT"
        )
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun withPermissions(required: List<String>, action: () -> Unit) {
        val missing = required.filterNot { granted(it) }
        if (missing.isEmpty()) {
            action()
            return
        }
        pendingRequired = required
        pendingAction = action
        permissionLauncher.launch(missing.toTypedArray())
    }

    private fun bluetoothOn(): Boolean =
        (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?)?.adapter?.isEnabled == true

    // ---------------------------------------------------------------- rendering

    private fun hostName(h: WifiDirectShare.NearbyHost): String =
        h.descriptor.label.ifBlank { getString(R.string.nearby_unnamed_host, h.deviceAddress.takeLast(5)) }

    private fun setCheckedQuietly(v: CompoundButton, checked: Boolean, l: CompoundButton.OnCheckedChangeListener) {
        if (v.isChecked == checked) return
        v.setOnCheckedChangeListener(null)
        v.isChecked = checked
        v.setOnCheckedChangeListener(l)
    }

    private fun render(s: MeshController.State) {
        val coreRunning = NearbyIntegration.coreRunning

        // Share
        setCheckedQuietly(binding.switchShare, s.sharing != null || s.shareStarting, shareListener)
        binding.switchShare.isEnabled = s.wifiDirectSupported && s.connectedTo == null && s.connecting == null
        val sharing = s.sharing
        binding.tvShareStatus.visibility = if (s.shareStarting || (sharing != null && !coreRunning)) View.VISIBLE else View.GONE
        binding.tvShareStatus.text = if (s.shareStarting) getString(R.string.nearby_share_starting)
        else getString(R.string.nearby_share_needs_core)
        binding.btnShareConnect.visibility = if (sharing != null && !coreRunning) View.VISIBLE else View.GONE
        binding.layoutShareInfo.visibility = if (sharing != null) View.VISIBLE else View.GONE
        if (sharing != null) {
            binding.tvShareNetwork.text = getString(R.string.nearby_share_network, sharing.networkName)
            binding.tvSharePassword.text = getString(R.string.nearby_share_password, sharing.passphrase)
            binding.tvShareProxy.text = getString(R.string.nearby_share_proxy, sharing.ownerAddress, MeshController.MESH_HTTP_PORT)
            if (qrForNetwork != sharing.networkName) {
                qrForNetwork = sharing.networkName
                binding.ivShareQr.setImageBitmap(
                    QRCodeDecoder.createQRCode(ShareDescriptor.wifiQrPayload(sharing.networkName, sharing.passphrase), 600)
                )
            }
        } else {
            qrForNetwork = null
            binding.ivShareQr.setImageDrawable(null)
        }

        // Join
        binding.btnFind.text = getString(if (s.finding) R.string.nearby_stop_finding else R.string.nearby_find)
        binding.btnFind.isEnabled = s.wifiDirectSupported && sharing == null && !s.shareStarting && s.connectedTo == null
        binding.listNearby.removeAllViews()
        if (s.connectedTo == null) {
            s.nearby.forEach { host ->
                val b = Button(this)
                b.text = getString(R.string.nearby_join, hostName(host))
                b.isEnabled = s.connecting == null
                b.setOnClickListener { withPermissions(wifiPermissions()) { MeshController.join(host) } }
                binding.listNearby.addView(b)
            }
        }
        val connecting = s.connecting
        val joined = s.connectedTo
        binding.tvJoined.visibility = if (connecting != null || joined != null) View.VISIBLE else View.GONE
        binding.tvJoined.text = when {
            joined != null -> getString(R.string.nearby_joined, hostName(joined))
            connecting != null -> getString(R.string.nearby_joining, hostName(connecting))
            else -> ""
        }
        binding.btnJoinConnect.visibility = if (joined != null && !coreRunning) View.VISIBLE else View.GONE
        binding.btnLeave.visibility = if (connecting != null || joined != null) View.VISIBLE else View.GONE

        // Relay
        setCheckedQuietly(binding.switchRelay, s.relayOn, relayListener)
        binding.switchRelay.isEnabled = s.relayAvailable
        val ble = s.ble
        binding.tvRelayStatus.visibility = View.VISIBLE
        binding.tvRelayStatus.text = when {
            !s.relayAvailable -> getString(R.string.nearby_relay_unavailable)
            s.relayOn && ble != null -> {
                val line = getString(R.string.nearby_relay_status, ble.peersSeen, ble.syncs)
                if (ble.error == "advertise_unsupported") line + "\n" + getString(R.string.nearby_relay_no_advertise) else line
            }
            else -> {
                binding.tvRelayStatus.visibility = View.GONE
                ""
            }
        }
        val latest = s.latestBundle
        binding.tvBundle.text = when {
            latest == null -> getString(R.string.nearby_bundle_none)
            latest.opaque -> getString(R.string.nearby_bundle_info_opaque, formatDate(latest.createdAtSec), formatDate(latest.validUntilSec))
            else -> getString(R.string.nearby_bundle_info, formatDate(latest.createdAtSec), formatDate(latest.validUntilSec), latest.linkCount)
        }

        // Errors
        val err = s.lastError?.let { errorText(it) }
        if (err != null) showError(err) else binding.tvError.visibility = View.GONE
    }

    private fun errorText(code: String): String? = when {
        code == "advertise_unsupported" -> null // shown under the relay status
        code == "bluetooth_off" -> getString(R.string.nearby_error_bluetooth_off)
        code == "wifi_off" -> getString(R.string.nearby_error_wifi_off)
        code == "wifi_direct_unsupported" -> getString(R.string.nearby_error_unsupported)
        code == "wifi_direct_in_use" -> getString(R.string.nearby_error_wifi_direct_in_use)
        code == "no_trusted_key" -> getString(R.string.nearby_relay_unavailable)
        else -> getString(R.string.nearby_error_generic, code)
    }

    private fun showError(text: String) {
        binding.tvError.text = text
        binding.tvError.visibility = View.VISIBLE
    }

    /** Persian UI shows the Solar Hijri calendar; other languages the local default. */
    private fun formatDate(sec: Long): String {
        val date = Date(sec * 1000)
        val locale = if (Build.VERSION.SDK_INT >= 24) resources.configuration.locales[0]
        else @Suppress("DEPRECATION") resources.configuration.locale
        if (Build.VERSION.SDK_INT >= 24 && locale.language == "fa") {
            val fmt = android.icu.text.DateFormat.getDateTimeInstance(
                android.icu.text.DateFormat.MEDIUM, android.icu.text.DateFormat.SHORT,
                android.icu.util.ULocale("fa_IR@calendar=persian")
            )
            return fmt.format(date)
        }
        return java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT, locale).format(date)
    }
}
