package com.v2ray.ang.mesh.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.util.Log
import com.v2ray.ang.mesh.core.Fragmenter
import com.v2ray.ang.mesh.core.MeshFormatException
import com.v2ray.ang.mesh.core.MeshPacket
import com.v2ray.ang.mesh.core.MessageStore
import com.v2ray.ang.mesh.core.Reassembler
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.UUID

/**
 * Store-and-forward flood over Bluetooth LE. Every device is both a GATT server and a client:
 *
 * - It advertises one service UUID (no device name) and scans for the same UUID.
 * - On finding a peer it connects, reads the peer's inventory (ids it has seen), writes the
 *   messages the peer lacks as fragments, and disconnects. The peer does the same towards us.
 * - One outgoing sync at a time, and each peer at most once per [peerCooldownMs], unless
 *   something new arrived in between.
 *
 * Callers must hold the Bluetooth permissions (BLUETOOTH_SCAN/ADVERTISE/CONNECT on API 31+,
 * BLUETOOTH, BLUETOOTH_ADMIN and location before that) and Bluetooth must be on.
 */
@SuppressLint("MissingPermission")
class BleMesh(
    private val context: Context,
    private val store: MessageStore,
    /** Verifies a packet before it is stored or relayed. False means drop it, never forward it. */
    private val accept: (MeshPacket) -> Boolean,
    private val onPacket: (MeshPacket) -> Unit,
    private val onStatus: (Status) -> Unit
) {
    data class Status(
        val running: Boolean,
        val advertising: Boolean,
        val peersSeen: Int,
        val syncs: Int,
        val error: String?
    )

    companion object {
        private const val TAG = "BleMesh"

        val SERVICE_UUID: UUID = UUID.fromString("6e1b3a20-5d2f-4c3e-9a51-8f0c2d7b4a10")
        val INVENTORY_UUID: UUID = UUID.fromString("6e1b3a21-5d2f-4c3e-9a51-8f0c2d7b4a10")
        val INBOX_UUID: UUID = UUID.fromString("6e1b3a22-5d2f-4c3e-9a51-8f0c2d7b4a10")

        private const val INVENTORY_MAX = 64
        private const val DESIRED_MTU = 247
        private const val SESSION_TIMEOUT_MS = 25_000L
        private const val QUEUE_MAX = 16

        fun encodeInventory(ids: LongArray): ByteArray {
            val n = minOf(ids.size, INVENTORY_MAX)
            val buf = ByteBuffer.allocate(1 + n * 8)
            buf.put(n.toByte())
            for (i in 0 until n) buf.putLong(ids[i])
            return buf.array()
        }

        fun decodeInventory(bytes: ByteArray): Set<Long> {
            if (bytes.isEmpty()) return emptySet()
            val buf = ByteBuffer.wrap(bytes)
            val n = buf.get().toInt() and 0xff
            val out = HashSet<Long>()
            for (i in 0 until n) {
                if (buf.remaining() < 8) break
                out.add(buf.long)
            }
            return out
        }
    }

    private val peerCooldownMs = 60_000L

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?
    private val adapter: BluetoothAdapter? get() = btManager?.adapter

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var gattServer: BluetoothGattServer? = null
    private var advertising = false
    private var running = false
    private var lastError: String? = null

    private val reassembler = Reassembler()
    private val inventorySnapshots = HashMap<String, ByteArray>()
    private val lastSynced = HashMap<String, Long>()
    private val queue = ArrayDeque<BluetoothDevice>()
    private val peersSeen = HashSet<String>()
    private var syncCount = 0
    private var session: Session? = null

    val isRunning: Boolean get() = running

    fun start(): Boolean {
        if (running) return true
        val a = adapter
        if (a == null || !a.isEnabled) {
            lastError = "bluetooth_off"
            publishStatus()
            return false
        }
        val t = HandlerThread("ble-mesh").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        running = true
        lastError = null
        handler?.post {
            try {
                openServer()
                startAdvertising()
                startScan()
            } catch (e: Exception) {
                Log.w(TAG, "start failed", e)
                lastError = e.javaClass.simpleName
            }
            publishStatus()
        }
        return true
    }

    fun stop() {
        if (!running) return
        running = false
        val h = handler
        h?.post {
            try {
                adapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (e: Exception) { /* adapter may be off already */ }
            try {
                adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
            } catch (e: Exception) { }
            advertising = false
            session?.close()
            session = null
            queue.clear()
            try {
                gattServer?.close()
            } catch (e: Exception) { }
            gattServer = null
            reassembler.clear()
            inventorySnapshots.clear()
            lastSynced.clear()
            peersSeen.clear()
            publishStatus()
            thread?.quitSafely()
            thread = null
            handler = null
        }
    }

    /** Puts one of our own messages into the flood. */
    fun publish(packet: MeshPacket) {
        if (store.offer(packet, fromNetwork = false) == MessageStore.Result.NEW) {
            handler?.post { lastSynced.clear() }
        }
    }

    // ---------------------------------------------------------------- GATT server

    private fun openServer() {
        val server = btManager?.openGattServer(context, serverCallback) ?: throw IllegalStateException("no gatt server")
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                INVENTORY_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
        )
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                INBOX_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
        )
        server.addService(service)
        gattServer = server
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic
        ) {
            val server = gattServer ?: return
            if (characteristic.uuid != INVENTORY_UUID) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                return
            }
            // A long read arrives as several requests with growing offsets: answer from one snapshot.
            val value = synchronized(inventorySnapshots) {
                if (offset == 0 || !inventorySnapshots.containsKey(device.address)) {
                    inventorySnapshots[device.address] = encodeInventory(store.inventory(INVENTORY_MAX))
                }
                inventorySnapshots[device.address]!!
            }
            if (offset > value.size) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            val server = gattServer ?: return
            val ok = characteristic.uuid == INBOX_UUID && !preparedWrite && offset == 0 && value != null
            if (responseNeeded) {
                server.sendResponse(
                    device, requestId,
                    if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_WRITE_NOT_PERMITTED,
                    offset, null
                )
            }
            if (!ok) return
            val whole = reassembler.accept(device.address, value!!) ?: return
            handler?.post { receive(whole) }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                synchronized(inventorySnapshots) { inventorySnapshots.remove(device.address) }
            }
        }
    }

    private fun receive(bytes: ByteArray) {
        val packet = try {
            MeshPacket.decode(bytes)
        } catch (e: MeshFormatException) {
            return
        }
        if (store.hasSeen(packet.id)) return
        val verified = try {
            accept(packet)
        } catch (e: Exception) {
            false
        }
        if (!verified) {
            store.reject(packet)
            return
        }
        if (store.offer(packet, fromNetwork = true) == MessageStore.Result.NEW) {
            // Something new: let every neighbour be synced again soon.
            lastSynced.clear()
            try {
                onPacket(packet)
            } catch (e: Exception) {
                Log.w(TAG, "listener failed", e)
            }
        }
    }

    // ---------------------------------------------------------------- advertising and scanning

    private fun startAdvertising() {
        val advertiser = adapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            // Some phones cannot advertise; they still sync outward as clients.
            lastError = "advertise_unsupported"
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        advertiser.startAdvertising(settings, data, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            handler?.post {
                advertising = true
                publishStatus()
            }
        }

        override fun onStartFailure(errorCode: Int) {
            handler?.post {
                advertising = false
                lastError = "advertise_failed_$errorCode"
                publishStatus()
            }
        }
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: throw IllegalStateException("no scanner")
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        scanner.startScan(filters, settings, scanCallback)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler?.post { onPeerSeen(result.device) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            handler?.post { results.forEach { onPeerSeen(it.device) } }
        }

        override fun onScanFailed(errorCode: Int) {
            handler?.post {
                lastError = "scan_failed_$errorCode"
                publishStatus()
            }
        }
    }

    private fun onPeerSeen(device: BluetoothDevice) {
        if (!running) return
        if (peersSeen.add(device.address)) publishStatus()
        val last = lastSynced[device.address] ?: 0L
        if (System.currentTimeMillis() - last < peerCooldownMs) return
        if (session?.device?.address == device.address) return
        if (queue.any { it.address == device.address }) return
        if (queue.size >= QUEUE_MAX) return
        queue.add(device)
        pump()
    }

    private fun pump() {
        if (!running || session != null) return
        val next = queue.poll() ?: return
        lastSynced[next.address] = System.currentTimeMillis()
        session = Session(next).also { it.begin() }
    }

    private fun sessionDone(s: Session, delivered: Boolean) {
        if (session !== s) return
        session = null
        if (delivered) syncCount++
        publishStatus()
        pump()
    }

    private fun publishStatus() {
        val st = Status(running, advertising, peersSeen.size, syncCount, lastError)
        try {
            onStatus(st)
        } catch (e: Exception) { }
    }

    // ---------------------------------------------------------------- outgoing sync session

    /** One client connection: MTU, discover, read inventory, write what is missing, leave. */
    private inner class Session(val device: BluetoothDevice) {
        private var gatt: BluetoothGatt? = null
        private var frames: ArrayDeque<ByteArray> = ArrayDeque()
        private var mtu = 23
        private var finished = false
        private var wroteAny = false
        private val timeout = Runnable { finish(false) }

        fun begin() {
            handler?.postDelayed(timeout, SESSION_TIMEOUT_MS)
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, callback)
            }
            if (gatt == null) finish(false)
        }

        fun close() {
            finished = true
            handler?.removeCallbacks(timeout)
            try {
                gatt?.disconnect()
                gatt?.close()
            } catch (e: Exception) { }
            gatt = null
        }

        private fun finish(delivered: Boolean) {
            if (finished) return
            close()
            sessionDone(this, delivered)
        }

        @Suppress("DEPRECATION")
        private fun writeNext(g: BluetoothGatt) {
            val frame = frames.poll()
            if (frame == null) {
                finish(wroteAny)
                return
            }
            val ch = g.getService(SERVICE_UUID)?.getCharacteristic(INBOX_UUID)
            if (ch == null) {
                finish(false)
                return
            }
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = frame
            if (!g.writeCharacteristic(ch)) finish(false)
        }

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                handler?.post {
                    if (finished) return@post
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        if (!g.requestMtu(DESIRED_MTU)) g.discoverServices()
                    } else {
                        finish(false)
                    }
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
                handler?.post {
                    if (finished) return@post
                    if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
                    if (!g.discoverServices()) finish(false)
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                handler?.post {
                    if (finished) return@post
                    val ch = g.getService(SERVICE_UUID)?.getCharacteristic(INVENTORY_UUID)
                    if (status != BluetoothGatt.GATT_SUCCESS || ch == null || !g.readCharacteristic(ch)) {
                        finish(false)
                    }
                }
            }

            @Deprecated("Deprecated in API 33; kept for minSdk 21")
            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                @Suppress("DEPRECATION")
                val value = ch.value ?: ByteArray(0)
                handler?.post { onInventory(g, status, value) }
            }

            override fun onCharacteristicRead(
                g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int
            ) {
                handler?.post { onInventory(g, status, value) }
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                handler?.post {
                    if (finished) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        finish(false)
                        return@post
                    }
                    wroteAny = true
                    writeNext(g)
                }
            }
        }

        private fun onInventory(g: BluetoothGatt, status: Int, value: ByteArray) {
            if (finished) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finish(false)
                return
            }
            val theirs = decodeInventory(value)
            val missing = store.missingFor(theirs)
            if (missing.isEmpty()) {
                finish(false)
                return
            }
            val frameSize = mtu - 3
            missing.forEach { p ->
                try {
                    frames.addAll(Fragmenter.split(p.encode(), frameSize))
                } catch (e: IllegalArgumentException) {
                    // too large for this link's MTU; skip it
                }
            }
            writeNext(g)
        }
    }
}
