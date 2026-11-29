package dev.offlineshare.transport

import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.BootstrapCandidateType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ConnectionManagerFallbackTest {

    private class FakeChannel(
        override val transportType: BootstrapCandidateType,
        override val peerDescription: String = "fake-peer",
        override val transportDisplayLabel: String = transportType.name,
    ) : DuplexChannel {
        override val input: InputStream = ByteArrayInputStream(ByteArray(0))
        override val output: OutputStream = ByteArrayOutputStream()
        override fun close() = Unit
    }

    private class FakeHostHandle(
        override val candidates: List<BootstrapCandidate>,
        private val acceptBehavior: suspend () -> DuplexChannel,
    ) : TransportHostHandle {
        val fullClosed = AtomicBoolean(false)
        val keepLinkClosed = AtomicBoolean(false)

        override suspend fun accept(timeoutMs: Long): DuplexChannel = acceptBehavior()

        override fun closeAcceptingKeepLink() {
            keepLinkClosed.set(true)
        }

        override fun close() {
            fullClosed.set(true)
        }
    }

    private class FakeAdapter(
        override val type: BootstrapCandidateType,
        override val priority: Int,
        private val supported: Boolean = true,
        private val missing: List<TransportRequirement> = emptyList(),
        private val onHost: (suspend (HostingSession) -> TransportHostHandle)? = null,
        private val onConnect: (suspend (BootstrapCandidate, Long) -> DuplexChannel)? = null,
    ) : TransportAdapter {
        var connectCalls = 0
            private set
        var hostCalls = 0
            private set

        override fun isSupported(): Boolean = supported
        override fun missingRequirements(): List<TransportRequirement> = missing

        override suspend fun host(session: HostingSession): TransportHostHandle {
            hostCalls++
            return onHost?.invoke(session) ?: error("No host configured for $type")
        }

        override suspend fun connect(candidate: BootstrapCandidate, timeoutMs: Long): DuplexChannel {
            connectCalls++
            return onConnect?.invoke(candidate, timeoutMs) ?: error("No connect configured for $type")
        }

        override suspend fun close() = Unit
    }

    @Test
    fun `lan timeout falls back to wifi direct blocker then succeeds on local hotspot`() = runBlocking {
        val lan = FakeAdapter(
            type = BootstrapCandidateType.LAN_IPV4_TCP,
            priority = 1,
            onConnect = { _, _ ->
                delay(500L) // Exceeds short lanTimeoutMs below
                FakeChannel(BootstrapCandidateType.LAN_IPV4_TCP)
            },
        )
        val wfd = FakeAdapter(
            type = BootstrapCandidateType.WIFI_DIRECT,
            priority = 2,
            missing = listOf(TransportRequirement.LocationToggleDisabled),
        )
        val hotspot = FakeAdapter(
            type = BootstrapCandidateType.LOCAL_HOTSPOT,
            priority = 3,
            onConnect = { _, _ -> FakeChannel(BootstrapCandidateType.LOCAL_HOTSPOT, transportDisplayLabel = "Local Hotspot (TLS)") },
        )

        val cm = ConnectionManager(listOf(hotspot, wfd, lan)) // intentionally unsorted input
        val result = cm.connectToCandidates(
            candidates = listOf(
                BootstrapCandidate.LocalHotspot("DIRECT-hs", "secretpass99", 40003),
                BootstrapCandidate.WifiDirect(2, "DIRECT-wfd", "secretpass88", 40002),
                BootstrapCandidate.LanIpv4Tcp(byteArrayOf(192.toByte(), 168.toByte(), 1, 50), 40001),
            ),
            trustPolicy = TlsTrustPolicy.SasCapture,
            lanTimeoutMs = 80L,
            fallbackTimeoutMs = 1_000L,
        )

        assertNotNull(result.channel)
        assertEquals(BootstrapCandidateType.LOCAL_HOTSPOT, result.channel!!.transportType)
        assertEquals(1, lan.connectCalls)
        assertEquals(0, wfd.connectCalls)
        assertEquals(1, hotspot.connectCalls)

        assertEquals(2, result.failureLogs.size)
        assertEquals(BootstrapCandidateType.LAN_IPV4_TCP, result.failureLogs[0].transportType)
        assertEquals("TIMEOUT", result.failureLogs[0].reasonCode)
        assertEquals(BootstrapCandidateType.WIFI_DIRECT, result.failureLogs[1].transportType)
        assertEquals("MISSING_LOCATION", result.failureLogs[1].reasonCode)
        assertEquals(listOf(TransportRequirement.LocationToggleDisabled), result.missingRequirements)
    }

    @Test
    fun `failure logs never leak ssid or passphrase secrets from exception messages`() = runBlocking {
        val secretSsid = "DIRECT-XY-SECRET99"
        val secretPass = "SuperSecretPassphrase42"
        val lan = FakeAdapter(
            type = BootstrapCandidateType.LAN_IPV4_TCP,
            priority = 1,
            onConnect = { _, _ ->
                throw IOException("Connect failed for ssid=$secretSsid passphrase=$secretPass")
            },
        )

        val cm = ConnectionManager(listOf(lan))
        val result = cm.connectToCandidates(
            candidates = listOf(BootstrapCandidate.LanIpv4Tcp(byteArrayOf(10, 0, 0, 2), 12345)),
            trustPolicy = TlsTrustPolicy.SasCapture,
            lanTimeoutMs = 500L,
        )

        assertNull(result.channel)
        assertEquals(1, result.failureLogs.size)
        val log = result.failureLogs[0]
        assertEquals("IO_ERROR", log.reasonCode)
        assertFalse(log.toString().contains(secretSsid))
        assertFalse(log.toString().contains(secretPass))
    }

    @Test
    fun `transport preference overrides candidate priority order`() = runBlocking {
        val lan = FakeAdapter(
            type = BootstrapCandidateType.LAN_IPV4_TCP,
            priority = 1,
            onConnect = { _, _ -> FakeChannel(BootstrapCandidateType.LAN_IPV4_TCP) },
        )
        val wfd = FakeAdapter(
            type = BootstrapCandidateType.WIFI_DIRECT,
            priority = 2,
            onConnect = { _, _ -> FakeChannel(BootstrapCandidateType.WIFI_DIRECT) },
        )
        val hotspot = FakeAdapter(
            type = BootstrapCandidateType.LOCAL_HOTSPOT,
            priority = 3,
            onConnect = { _, _ -> FakeChannel(BootstrapCandidateType.LOCAL_HOTSPOT) },
        )

        val cm = ConnectionManager(listOf(lan, wfd, hotspot))
        val result = cm.connectToCandidates(
            candidates = listOf(
                BootstrapCandidate.LanIpv4Tcp(byteArrayOf(192.toByte(), 168.toByte(), 0, 2), 9001),
                BootstrapCandidate.WifiDirect(2, "DIRECT-ab", "pass1234", 9002),
                BootstrapCandidate.LocalHotspot("AndroidShare_12", "pass5678", 9003),
            ),
            trustPolicy = TlsTrustPolicy.SasCapture,
            preference = TransportPreference.WIFI_DIRECT_ONLY,
        )

        assertEquals(BootstrapCandidateType.WIFI_DIRECT, result.channel?.transportType)
        assertEquals(0, lan.connectCalls)
        assertEquals(1, wfd.connectCalls)
        assertEquals(0, hotspot.connectCalls)
    }

    @Test
    fun `multi transport host returns winning channel and closes losers immediately`() = runBlocking {
        val lanRelease = CompletableDeferred<Unit>()
        lateinit var lanHandle: FakeHostHandle
        lateinit var wfdHandle: FakeHostHandle

        val lan = FakeAdapter(
            type = BootstrapCandidateType.LAN_IPV4_TCP,
            priority = 1,
            onHost = {
                lanHandle = FakeHostHandle(
                    candidates = listOf(BootstrapCandidate.LanIpv4Tcp(byteArrayOf(192.toByte(), 168.toByte(), 1, 10), 50001)),
                    acceptBehavior = {
                        lanRelease.await()
                        FakeChannel(BootstrapCandidateType.LAN_IPV4_TCP)
                    },
                )
                lanHandle
            },
        )
        val wfd = FakeAdapter(
            type = BootstrapCandidateType.WIFI_DIRECT,
            priority = 2,
            onHost = {
                delay(40L)
                wfdHandle = FakeHostHandle(
                    candidates = listOf(BootstrapCandidate.WifiDirect(2, "DIRECT-ab", "pass1234", 50002)),
                    acceptBehavior = {
                        delay(20L)
                        FakeChannel(BootstrapCandidateType.WIFI_DIRECT)
                    },
                )
                wfdHandle
            },
        )
        val hotspot = FakeAdapter(
            type = BootstrapCandidateType.LOCAL_HOTSPOT,
            priority = 3,
            onHost = {
                FakeHostHandle(
                    candidates = listOf(BootstrapCandidate.LocalHotspot("hs", "pass1234", 50003)),
                    acceptBehavior = { FakeChannel(BootstrapCandidateType.LOCAL_HOTSPOT) },
                )
            },
        )

        val snapshots = mutableListOf<HostSnapshot>()
        val cm = ConnectionManager(listOf(lan, wfd, hotspot))
        val multi = cm.startMultiTransportHost(
            session = HostingSession(ByteArray(8), serviceName = "TestHost"),
            captureClientCert = true,
            preference = TransportPreference.AUTO,
            acceptTimeoutMs = 5_000L,
            onSnapshotChanged = { synchronized(snapshots) { snapshots += it } },
        )

        val channel = multi.acceptFirstClient(5_000L)
        assertEquals(BootstrapCandidateType.WIFI_DIRECT, channel.transportType)
        // Loser (LAN) is fully closed; winner (Wi-Fi Direct) stopped accepting while keeping link alive.
        assertTrue(lanHandle.fullClosed.get())
        assertTrue(wfdHandle.keepLinkClosed.get())
        assertFalse(wfdHandle.fullClosed.get())
        // In AUTO mode, once Wi-Fi Direct starts, LocalHotspot must not be launched concurrently.
        assertEquals(0, hotspot.hostCalls)

        lanRelease.complete(Unit)
        multi.close()
    }

    @Test
    fun `multi transport host in auto falls back to local hotspot when wifi direct fails`() = runBlocking {
        val wfd = FakeAdapter(
            type = BootstrapCandidateType.WIFI_DIRECT,
            priority = 2,
            onHost = { throw TransportBlockerException(TransportRequirement.HotspotConflict, "P2P busy") },
        )
        val hotspot = FakeAdapter(
            type = BootstrapCandidateType.LOCAL_HOTSPOT,
            priority = 3,
            onHost = {
                FakeHostHandle(
                    candidates = listOf(BootstrapCandidate.LocalHotspot("AndroidShare_99", "pass1234", 51000)),
                    acceptBehavior = { FakeChannel(BootstrapCandidateType.LOCAL_HOTSPOT) },
                )
            },
        )

        val cm = ConnectionManager(listOf(wfd, hotspot))
        val multi = cm.startMultiTransportHost(
            session = HostingSession(ByteArray(8), serviceName = "FallbackHost"),
            captureClientCert = false,
            preference = TransportPreference.AUTO,
            acceptTimeoutMs = 3_000L,
        )

        val ch = multi.acceptFirstClient(3_000L)
        assertEquals(BootstrapCandidateType.LOCAL_HOTSPOT, ch.transportType)
        val snap = multi.snapshot()
        assertEquals(1, snap.candidates.size)
        assertTrue(snap.missingRequirements.contains(TransportRequirement.HotspotConflict))
        assertEquals("HOTSPOT_CONFLICT", snap.failureLogs.first().reasonCode)
        multi.close()
    }

    @Test
    fun `multi transport host fails fast with requirements when no transport can start`() = runBlocking {
        val wfd = FakeAdapter(
            type = BootstrapCandidateType.WIFI_DIRECT,
            priority = 2,
            missing = listOf(TransportRequirement.WifiDisabled),
        )
        val cm = ConnectionManager(listOf(wfd))
        val multi = cm.startMultiTransportHost(
            session = HostingSession(ByteArray(8), serviceName = "NoWifiHost"),
            captureClientCert = true,
            preference = TransportPreference.WIFI_DIRECT_ONLY,
            acceptTimeoutMs = 10_000L,
        )

        var caught: TransportHostUnavailableException? = null
        try {
            multi.acceptFirstClient(10_000L)
        } catch (e: TransportHostUnavailableException) {
            caught = e
        } finally {
            multi.close()
        }

        assertNotNull(caught)
        assertEquals(listOf(TransportRequirement.WifiDisabled), caught!!.missingRequirements)
    }
}
