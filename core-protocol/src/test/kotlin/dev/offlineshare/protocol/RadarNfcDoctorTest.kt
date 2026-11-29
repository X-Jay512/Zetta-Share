package dev.offlineshare.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadarNfcDoctorTest {

    @Test
    fun `nfc apdu protocol transfers multi chunk bootstrap payload reliably`() {
        val payload = ByteArray(510) { (it * 7 + 3).toByte() }
        val selectCmd = NfcApduProtocol.buildSelectCommand()
        assertTrue(NfcApduProtocol.isSelectAidCommand(selectCmd))

        val selectResp = NfcApduProtocol.encodeSelectResponse(payload.size)
        assertEquals(payload.size, NfcApduProtocol.decodeSelectLength(selectResp))

        val reassembled = ArrayList<Byte>(payload.size)
        var offset = 0
        while (offset < payload.size) {
            val readCmd = NfcApduProtocol.buildReadChunkCommand(offset)
            val parsedOffset = NfcApduProtocol.parseReadChunkOffset(readCmd)
            assertEquals(offset, parsedOffset)

            val resp = NfcApduProtocol.encodeReadChunkResponse(payload, parsedOffset!!, maxChunkBytes = 220)
            assertTrue(NfcApduProtocol.hasSuccessStatus(resp))
            val chunk = NfcApduProtocol.stripStatusBytes(resp)
            assertTrue(chunk.isNotEmpty())
            chunk.forEach { reassembled += it }
            offset += chunk.size
        }

        assertArrayEquals(payload, reassembled.toByteArray())
        // Inactive HCE returns NOT_FOUND 6A82
        assertFalse(NfcApduProtocol.hasSuccessStatus(NfcApduProtocol.encodeSelectResponse(0)))
    }

    @Test
    fun `radar beacon and gatt announcement encode without tokens or cert fingerprints`() {
        val radarId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val beacon = RadarProtocolCodec.encodeScanResponseBeacon(modeFlag = 0x01, radarId = radarId)
        assertEquals(12, beacon.size)
        val decodedBeacon = RadarProtocolCodec.decodeScanResponseBeacon(beacon)
        assertNotNull(decodedBeacon)
        assertEquals(0x01, decodedBeacon!!.first)
        assertArrayEquals(radarId, decodedBeacon.second)

        val announcement = RadarGattAnnouncement(
            flags = 0x01,
            radarId = radarId,
            nickname = "PixelTest",
            candidates = listOf(
                BootstrapCandidate.LanIpv4Tcp(byteArrayOf(192.toByte(), 168.toByte(), 1, 22), 45555),
                BootstrapCandidate.WifiDirect(2, "DIRECT-ab", "pass1234", 45556),
            ),
        )
        val raw = RadarProtocolCodec.encodeGattPayload(announcement)
        val decoded = RadarProtocolCodec.decodeGattPayload(raw)
        assertEquals(announcement, decoded)
    }

    @Test
    fun `diagnostic scrubber redacts secrets ips filenames and urls`() {
        val dirty = "connect failed ssid=DIRECT-XY99 passphrase=Secret99 token=deadbeef path=/sdcard/DCIM/private.jpg " +
            "from https://x-jay512.github.io/X-Jay/p#SECRET123 host 192.168.49.1"
        val clean = DiagnosticScrubber.scrubLine(dirty)

        assertFalse(clean.contains("DIRECT-XY99"))
        assertFalse(clean.contains("Secret99"))
        assertFalse(clean.contains("deadbeef"))
        assertFalse(clean.contains("private.jpg"))
        assertFalse(clean.contains("SECRET123"))
        assertFalse(clean.contains("192.168.49.1"))
        assertTrue(clean.contains("192.168.x.x"))
        assertTrue(clean.contains("<redacted>"))
        assertTrue(clean.contains("<redacted-url>"))
    }
}
