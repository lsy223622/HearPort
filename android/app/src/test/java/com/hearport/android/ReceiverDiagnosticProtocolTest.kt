package com.hearport.android

import com.google.protobuf.ByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer

class ReceiverDiagnosticProtocolTest {
    @org.junit.Test fun firstReportChunkIncludesZeroIndexOnTheWire() {
        val chunk = hearport.v1.HearportV1.DiagnosticsReportChunk.newBuilder()
            .setSessionId(com.google.protobuf.ByteString.copyFrom(ByteArray(16)))
            .setChunkIndex(0)
            .setChunkData(com.google.protobuf.ByteString.copyFromUtf8("report"))
            .build()
        val decoded = hearport.v1.HearportV1.DiagnosticsReportChunk.parseFrom(chunk.toByteArray())
        org.junit.Assert.assertTrue(decoded.hasChunkIndex())
        org.junit.Assert.assertEquals(0, decoded.chunkIndex)
    }

    @get:Rule val temporary = TemporaryFolder()

    @Test fun reliableDiagnosticAcceptsFragmentedRecordsAndChecksGeneration() {
        val stream = -123
        val generation = 7
        val packet = ByteBuffer.allocate(92).putInt(stream).putInt(generation).array()
        val data = ByteBuffer.allocate(8 + 2 + packet.size).putInt(stream).putInt(generation)
            .putShort(packet.size.toShort()).put(packet).array()
        val reader = DiagnosticRecords(stream)
        val records = mutableListOf<ByteArray>()
        for (byte in data) reader.append(byteArrayOf(byte), records::add)
        reader.finish()
        assertEquals(1, records.size)
        assertArrayEquals(packet, records.single())
        data[17]++
        assertThrows(IllegalArgumentException::class.java) { DiagnosticRecords(stream).append(data) {} }
    }

    @Test fun musicRoundValidatesAlignmentAndCodec() {
        val manifest = ByteBuffer.allocate(24).put(4).put(2).put(32).put(3).putShort(60)
            .put(4).put(1).putInt(24_000).putInt(7).putShort(480).putShort(192).putShort(240).array()
        val round = MusicRound.decode(manifest)
        assertEquals(AudioEncoding.Opus192, round.encoding)
        assertTrue(round.reliable)
        val packet = ByteBuffer.allocate(92).putInt(42).putInt(7).putInt(24_004).putShort(480)
            .putShort(5).putLong(100_000_000).putLong(24_004L * 120).array()
        assertTrue(round.valid(packet))
        ByteBuffer.wrap(packet).putInt(8, 24_001).putLong(24, 24_001L * 120)
        assertTrue(!round.valid(packet))
    }

    @Test fun reportIsRetainedAcrossStoreInstancesAndBoundToSenderIdentity() {
        val peer = ByteArray(32) { 4 }
        val alternate = ByteArray(32) { 5 }
        val id = ByteString.copyFrom(ByteArray(16) { 6 })
        val directory = temporary.newFolder()
        val store = ReceiverDiagnostics(directory)
        val metrics = SessionMetrics(0, 0, 0, 0)
        val report = store.begin(peer, id, 42, 60, Path.Network, ReceiverDiagnosticKind.Timed, 10)
            .use { it.finish("interrupted", 42, PlaybackProfile(), metrics, "") }
        assertEquals(id, report.id)
        assertTrue(report.file.readText().contains("end_reason=interrupted"))
        val reopened = ReceiverDiagnostics(directory)
        assertNull(reopened.pending(alternate))
        val pending = reopened.pending(peer)
        assertNotNull(pending)
        assertEquals(report, pending)
        reopened.acknowledge(requireNotNull(pending))
        assertNull(reopened.pending(peer))
    }

    @Test fun networkReportPutsPacketTraceBeforePlaybackSections() {
        val packet = ByteBuffer.allocate(92).putInt(42).putInt(1).putInt(0).putShort(120)
            .putShort(4).putLong(10).putLong(0).array()
        val store = ReceiverDiagnostics(temporary.newFolder())
        val report = store.begin(ByteArray(32), ByteString.copyFrom(ByteArray(16)), 42, 60,
            Path.Network, ReceiverDiagnosticKind.Network, 10).use {
            it.packet(packet, 20, 10, 1, "accepted", 0)
            it.finish("duration_expired", 42, PlaybackProfile(), SessionMetrics(0, 0, 0, 0),
                "\nnetwork_probe_rounds_v4", "\nnetwork_probe_playback_v1")
        }
        val lines = report.file.readLines()
        val rounds = lines.indexOf("network_probe_rounds_v4")
        val trace = lines.indexOf("network_probe_trace_v3")
        val playback = lines.indexOf("network_probe_playback_v1")
        assertTrue(rounds in 0 until trace && playback > trace + 2)
        assertTrue(lines[trace + 2].startsWith("20\t42\t0\t92\t"))
    }
}
