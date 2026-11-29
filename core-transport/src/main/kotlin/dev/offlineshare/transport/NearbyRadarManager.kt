package dev.offlineshare.transport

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
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.DiagnosticScrubber
import dev.offlineshare.protocol.RadarGattAnnouncement
import dev.offlineshare.protocol.RadarProtocolCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class DiscoveredBleRadarPeer(
    val radarIdHex: String,
    val rssi: Int,
    val receiverHosting: Boolean,
    val device: BluetoothDevice,
    val lastSeenMs: Long,
)

data class MergedNearbyPeer(
    val id: String,
    val displayName: String,
    val sourceLabel: String,
    val lanHostPort: Pair<String, Int>? = null,
    val blePeer: DiscoveredBleRadarPeer? = null,
    val rssi: Int? = null,
)

/**
 * Nearby Radar using BLE rotating 8-byte random IDs + GATT candidate exchange + mDNS merge.
 * Every Radar transfer authenticates over TLS with Commit-Then-Reveal 6-digit SAS so no static
 * identifier or unauthenticated token is ever broadcast over BLE.
 */
class NearbyRadarManager(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val btAdapter: BluetoothAdapter? get() = btManager?.adapter

    fun isBleSupported(): Boolean =
        appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) && btAdapter != null

    fun isBluetoothEnabled(): Boolean =
        runCatching { btAdapter?.isEnabled == true }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun startRadarHost(
        nickname: String,
        receiverHosting: Boolean,
        initialCandidates: List<BootstrapCandidate>,
    ): RadarHostHandle? {
        if (!isBleSupported() || !isBluetoothEnabled()) return null
        if (!NetworkRequirements.hasBleAdvertisePermission(appContext)) return null
        val advertiser = btAdapter?.bluetoothLeAdvertiser ?: return null
        val mgr = btManager ?: return null

        val radarId = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val modeFlag = if (receiverHosting) 0x01 else 0x00
        val handle = RadarHostHandle(
            context = appContext,
            btManager = mgr,
            advertiser = advertiser,
            radarId = radarId,
            modeFlag = modeFlag,
            initialNickname = nickname,
            initialCandidates = initialCandidates,
        )
        return if (handle.start()) {
            handle
        } else {
            handle.close()
            null
        }
    }

    @SuppressLint("MissingPermission")
    fun scanBlePeers(): Flow<List<DiscoveredBleRadarPeer>> = callbackFlow {
        if (!isBleSupported() || !isBluetoothEnabled() || !NetworkRequirements.hasBleScanPermission(appContext)) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val scanner = btAdapter?.bluetoothLeScanner
        if (scanner == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }

        val discovered = LinkedHashMap<String, DiscoveredBleRadarPeer>()
        val lock = Any()

        fun publishSnapshot() {
            val now = System.currentTimeMillis()
            val list = synchronized(lock) {
                discovered.entries.removeAll { (_, v) -> now - v.lastSeenMs > PEER_EXPIRE_MS }
                discovered.values.sortedByDescending { it.rssi }
            }
            trySend(list)
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val manuf = result.scanRecord?.getManufacturerSpecificData(RadarProtocolCodec.MANUFACTURER_ID)
                    ?: return
                val decoded = RadarProtocolCodec.decodeScanResponseBeacon(manuf) ?: return
                val (modeFlag, radarId) = decoded
                val hex = DiagnosticScrubber.toSafeHex(radarId)
                val peer = DiscoveredBleRadarPeer(
                    radarIdHex = hex,
                    rssi = result.rssi,
                    receiverHosting = (modeFlag and 0x01) != 0,
                    device = result.device,
                    lastSeenMs = System.currentTimeMillis(),
                )
                synchronized(lock) {
                    discovered[hex] = peer
                }
                publishSnapshot()
            }
        }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        runCatching { scanner.startScan(listOf(filter), settings, callback) }
            .onFailure {
                trySend(emptyList())
                close(it)
                return@callbackFlow
            }

        val sweeper = launch {
            while (true) {
                delay(3_000L)
                publishSnapshot()
            }
        }

        awaitClose {
            sweeper.cancel()
            runCatching { scanner.stopScan(callback) }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun readGattAnnouncement(
        peer: DiscoveredBleRadarPeer,
        timeoutMs: Long = 8_000L,
    ): RadarGattAnnouncement = withContext(Dispatchers.IO) {
        if (!NetworkRequirements.hasBleScanPermission(appContext)) {
            throw TransportBlockerException(
                TransportRequirement.Permission(NetworkRequirements.requiredBleScanPermissions().first()),
                "Missing Bluetooth permission to connect to Radar peer",
            )
        }
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                var gattRef: BluetoothGatt? = null
                fun cleanup() {
                    runCatching {
                        gattRef?.disconnect()
                        gattRef?.close()
                    }
                    gattRef = null
                }

                val cb = object : BluetoothGattCallback() {
                    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                        if (!cont.isActive) {
                            cleanup()
                            return
                        }
                        if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
                            cleanup()
                            cont.resumeWithException(IOException("BLE GATT connection failed ($status)"))
                            return
                        }
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            val mtuRequested = runCatching { gatt.requestMtu(512) }.getOrDefault(false)
                            if (!mtuRequested) {
                                gatt.discoverServices()
                            }
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            cleanup()
                            cont.resumeWithException(IOException("BLE GATT peer disconnected"))
                        }
                    }

                    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                        if (cont.isActive) {
                            gatt.discoverServices()
                        }
                    }

                    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                        if (!cont.isActive) return
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            cleanup()
                            cont.resumeWithException(IOException("BLE service discovery failed ($status)"))
                            return
                        }
                        val svc = gatt.getService(SERVICE_UUID)
                        val ch = svc?.getCharacteristic(ANNOUNCEMENT_CHAR_UUID)
                        if (ch == null || !gatt.readCharacteristic(ch)) {
                            cleanup()
                            cont.resumeWithException(IOException("Zetta Share GATT service not found on peer"))
                        }
                    }

                    // API 33+ callback
                    override fun onCharacteristicRead(
                        gatt: BluetoothGatt,
                        characteristic: BluetoothGattCharacteristic,
                        value: ByteArray,
                        status: Int,
                    ) {
                        handleReadResult(value, status)
                    }

                    // API 24-32 callback
                    @Deprecated("Deprecated in API 33")
                    @Suppress("DEPRECATION")
                    override fun onCharacteristicRead(
                        gatt: BluetoothGatt,
                        characteristic: BluetoothGattCharacteristic,
                        status: Int,
                    ) {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                            handleReadResult(characteristic.value ?: ByteArray(0), status)
                        }
                    }

                    private fun handleReadResult(bytes: ByteArray, status: Int) {
                        if (!cont.isActive) return
                        cleanup()
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            cont.resumeWithException(IOException("BLE GATT read failed ($status)"))
                            return
                        }
                        try {
                            cont.resume(RadarProtocolCodec.decodeGattPayload(bytes))
                        } catch (t: Throwable) {
                            cont.resumeWithException(t)
                        }
                    }
                }

                cont.invokeOnCancellation { cleanup() }
                gattRef = peer.device.connectGatt(appContext, false, cb, BluetoothDevice.TRANSPORT_LE)
            }
        }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("7a657474-6153-4852-9001-000000000001")
        val ANNOUNCEMENT_CHAR_UUID: UUID = UUID.fromString("7a657474-6153-4852-9001-000000000002")
        private const val PEER_EXPIRE_MS = 12_000L

        /**
         * Pure merge function combining mDNS/UDP LAN peers and BLE Radar peers cleanly so both UI
         * and JVM unit tests verify deduplicated labels deterministically.
         */
        fun mergeDiscoveredPeers(
            lanPeers: List<DiscoveredLanPeer>,
            blePeers: List<DiscoveredBleRadarPeer>,
            resolvedBleNames: Map<String, RadarGattAnnouncement> = emptyMap(),
        ): List<MergedNearbyPeer> {
            val result = ArrayList<MergedNearbyPeer>()
            val matchedBleIds = HashSet<String>()

            for (lan in lanPeers) {
                val matchingBle = blePeers.firstOrNull { ble ->
                    val gatt = resolvedBleNames[ble.radarIdHex] ?: return@firstOrNull false
                    gatt.candidates.filterIsInstance<BootstrapCandidate.LanIpv4Tcp>().any { c ->
                        val ip = runCatching { InetAddress.getByAddress(c.addressBytes).hostAddress }.getOrNull()
                        ip == lan.hostIp && c.port == lan.port
                    }
                }
                if (matchingBle != null) {
                    matchedBleIds += matchingBle.radarIdHex
                }
                result += MergedNearbyPeer(
                    id = "lan:${lan.hostIp}:${lan.port}",
                    displayName = lan.displayName,
                    sourceLabel = if (matchingBle != null) "${lan.source} + BLE Radar" else lan.source,
                    lanHostPort = lan.hostIp to lan.port,
                    blePeer = matchingBle,
                    rssi = matchingBle?.rssi,
                )
            }

            for (ble in blePeers) {
                if (ble.radarIdHex in matchedBleIds) continue
                val resolved = resolvedBleNames[ble.radarIdHex]
                result += MergedNearbyPeer(
                    id = "ble:${ble.radarIdHex}",
                    displayName = resolved?.nickname ?: "Radar #${ble.radarIdHex.take(4).uppercase()}",
                    sourceLabel = if (ble.receiverHosting) "BLE Radar (Receiving)" else "BLE Radar",
                    lanHostPort = null,
                    blePeer = ble,
                    rssi = ble.rssi,
                )
            }
            return result
        }
    }
}

class RadarHostHandle internal constructor(
    private val context: Context,
    private val btManager: BluetoothManager,
    private val advertiser: android.bluetooth.le.BluetoothLeAdvertiser,
    private val radarId: ByteArray,
    private val modeFlag: Int,
    initialNickname: String,
    initialCandidates: List<BootstrapCandidate>,
) : Closeable {

    private val closed = AtomicBoolean(false)

    @Volatile
    private var payloadBytes: ByteArray = encodePayload(initialNickname, initialCandidates)
    private var gattServer: BluetoothGattServer? = null

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) = Unit
        override fun onStartFailure(errorCode: Int) = Unit
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val server = gattServer ?: return
            if (characteristic.uuid != NearbyRadarManager.ANNOUNCEMENT_CHAR_UUID) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }
            val data = payloadBytes
            if (offset < 0 || offset > data.size) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }
            val slice = data.copyOfRange(offset, data.size)
            server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
        }
    }

    @SuppressLint("MissingPermission")
    internal fun start(): Boolean {
        val server = runCatching { btManager.openGattServer(context, gattCallback) }.getOrNull()
            ?: return false
        gattServer = server

        val ch = BluetoothGattCharacteristic(
            NearbyRadarManager.ANNOUNCEMENT_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val svc = BluetoothGattService(
            NearbyRadarManager.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        ).apply {
            addCharacteristic(ch)
        }
        if (!server.addService(svc)) {
            close()
            return false
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(NearbyRadarManager.SERVICE_UUID))
            .build()
        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addManufacturerData(
                RadarProtocolCodec.MANUFACTURER_ID,
                RadarProtocolCodec.encodeScanResponseBeacon(modeFlag, radarId),
            )
            .build()

        return runCatching {
            advertiser.startAdvertising(settings, advData, scanResp, advertiseCallback)
            true
        }.getOrDefault(false)
    }

    fun updateAnnouncement(nickname: String, candidates: List<BootstrapCandidate>) {
        if (candidates.isNotEmpty()) {
            payloadBytes = encodePayload(nickname, candidates)
        }
    }

    private fun encodePayload(nickname: String, candidates: List<BootstrapCandidate>): ByteArray =
        RadarProtocolCodec.encodeGattPayload(
            RadarGattAnnouncement(
                flags = modeFlag,
                radarId = radarId,
                nickname = nickname,
                candidates = candidates,
            ),
        )

    @SuppressLint("MissingPermission")
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { advertiser.stopAdvertising(advertiseCallback) }
        runCatching { gattServer?.clearServices() }
        runCatching { gattServer?.close() }
        gattServer = null
    }
}
