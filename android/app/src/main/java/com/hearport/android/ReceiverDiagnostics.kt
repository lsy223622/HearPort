package com.hearport.android

import com.google.protobuf.ByteString
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal enum class ReceiverDiagnosticKind { Timed, Network, Music, Calibration }
internal enum class ReceiverDiagnosticPhase { Running, Uploading, Complete }

internal data class ReceiverDiagnosticState(
    val kind: ReceiverDiagnosticKind,
    val phase: ReceiverDiagnosticPhase,
    val endsAtNs: Long = 0,
    val round: Int = 0,
    val rounds: Int = 0,
    val reason: Int = 0,
    val musicProfile: PlaybackProfile? = null,
)

internal class ReceiverDiagnostics(private val directory: File) {
    data class Report(val file: File, val id: ByteString, val size: Int)

    private fun folder(peer: ByteArray) = File(directory, peer.toHex()).also {
        if (!it.isDirectory && !it.mkdirs() && !it.isDirectory) {
            throw IOException("Could not open the diagnostics folder")
        }
    }

    fun begin(
        peer: ByteArray, id: ByteString, stream: Int, duration: Int, path: Path,
        kind: ReceiverDiagnosticKind, now: Long,
    ): Capture = Capture(folder(peer), id, stream, duration, path, kind, now)

    @Synchronized
    fun pending(peer: ByteArray): Report? = folder(peer).listFiles()
        ?.filter { it.name.matches(Regex("[0-9a-f]{32}\\.report")) }
        ?.minByOrNull { it.lastModified() }?.let { file ->
            val id = file.nameWithoutExtension.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val size = file.length()
            if (size !in 1L..MAX_REPORT_BYTES.toLong()) throw IOException("Invalid pending diagnostic report")
            Report(file, ByteString.copyFrom(id), size.toInt())
        }

    @Synchronized
    fun acknowledge(report: Report) {
        Files.deleteIfExists(report.file.toPath())
    }

    class Capture(
        private val folder: File,
        val id: ByteString,
        val stream: Int,
        val duration: Int,
        private val path: Path,
        private val kind: ReceiverDiagnosticKind,
        val started: Long,
    ) : Closeable {
        private val samples = File.createTempFile("samples-", ".partial", folder)
        private val writer = samples.bufferedWriter()
        private val clocks = ArrayList<String>()
        private val summaries = ArrayList<String>()
        private var traceBytes = 0
        private var traceRows = 0
        private var dropped = 0

        fun clock(sent: Long, received: Long, replied: Long, now: Long, accepted: Boolean, uncertainty: Long?) {
            if (clocks.size >= 100_000) return
            clocks += "$sent\t$received\t$replied\t$now\t${if (accepted) 1 else 0}\t0\t${uncertainty ?: 0}"
        }

        fun packet(
            packet: ByteArray, now: Long, captured: Long?, uncertainty: Long?, disposition: String,
            bufferedMs: Int, timed: Boolean = true,
        ) {
            val streamId = packet.i32(0).toUInt()
            val row = if (kind == ReceiverDiagnosticKind.Network && packet.size >= 32) {
                "$now\t$streamId\t${packet.i32(8).toUInt()}\t${packet.size}\t$now\t${packet.size}\t1" +
                    "\t${packet.i64(16)}\t${packet.i64(24).toULong()}\t${packet.i32(4).toUInt()}\t${packet.u16(14)}" +
                    "\t${captured ?: 0}\t${uncertainty ?: 0}"
            } else {
                "$now\t$streamId\t${packet.i32(if (timed) 8 else 4).toUInt()}" +
                    "\t$disposition\tnone\t${bufferedMs * 2 / 5}"
            }
            if (traceBytes + row.length + 1 > MAX_TRACE_BYTES) {
                dropped++
                return
            }
            writer.appendLine(row)
            traceBytes += row.length + 1
            traceRows++
        }

        fun compressionSummary(summary: String) { summaries += summary }

        fun finish(
            reason: String, now: Long, profile: PlaybackProfile, metrics: SessionMetrics,
            extra: String, trailing: String = "",
        ): Report {
            writer.close()
            val temporary = File.createTempFile("report-", ".partial", folder)
            val target = File(folder, id.toByteArray().toHex() + ".report")
            try {
                temporary.bufferedWriter().use { report ->
                    report.appendLine("HearPort receiver diagnostic report")
                    report.appendLine("format_version=1")
                    report.appendLine("physical_path=${path.name.lowercase()}")
                    report.appendLine("connection_id=${id.toByteArray().toHex()}")
                    report.appendLine("session_id=${id.toByteArray().toHex()}")
                    report.appendLine("stream_id=${stream.toUInt()}")
                    report.appendLine("duration_seconds=$duration")
                    report.appendLine("started_at_uptime_ns=$started")
                    report.appendLine("finished_at_uptime_ns=$now")
                    report.appendLine("elapsed_ns=${now - started}")
                    report.appendLine("end_reason=$reason")
                    if (kind == ReceiverDiagnosticKind.Network) report.appendLine("probe_mode=network")
                    report.appendLine("trace_records=$traceRows")
                    report.appendLine("trace_dropped=$dropped")
                    report.appendLine("trace_sequence_stride=${if (kind == ReceiverDiagnosticKind.Music) 16 else 1}")
                    report.appendLine("target_ms=${profile.targetMs}")
                    report.appendLine("maximum_ms=${profile.maximumMs}")
                    report.appendLine("output_reserve_ms=${profile.outputReserveMs}")
                    report.appendLine("received=${metrics.received}")
                    report.appendLine("rendered=${metrics.rendered}")
                    report.appendLine("underruns=${metrics.underruns}")
                    report.appendLine()
                    report.appendLine("clock_exchange_v1")
                    report.appendLine("local_sent_ns\tremote_received_ns\tremote_sent_ns\tlocal_received_ns\taccepted\tmapping_age_ns\tuncertainty_ns")
                    clocks.forEach { report.appendLine(it) }
                    if (summaries.isNotEmpty()) {
                        report.appendLine("\ncompression_summary_json_v1")
                        summaries.forEach { report.appendLine(it) }
                    }
                    if (extra.isNotEmpty()) report.appendLine(extra)
                    if (kind == ReceiverDiagnosticKind.Network) {
                        report.appendLine("\nnetwork_probe_trace_v3")
                        report.appendLine("received_at_ns\tstream_id\tsequence\tpayload_bytes\trecorded_at_ns\tcallback_bytes\tcallback_packets\tcaptured_at_ns\tsource_frame\tgeneration\tkind\tmapped_captured_at_ns\tuncertainty_ns")
                    } else {
                        report.appendLine("\npacket_trace_v1")
                        report.appendLine("received_at_ns\tstream_id\tsequence\tdisposition\tjitter_result\tfill_packets")
                    }
                    samples.bufferedReader().use { it.copyTo(report) }
                    if (trailing.isNotEmpty()) report.appendLine(trailing)
                    report.appendLine("\napp_diagnostics_v1")
                }
                val size = temporary.length().toInt()
                check(size in 1..MAX_REPORT_BYTES)
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                return Report(target, id, size)
            } finally {
                samples.delete()
                temporary.delete()
            }
        }

        override fun close() {
            runCatching { writer.close() }
            samples.delete()
        }
    }

    private companion object {
        const val MAX_TRACE_BYTES = 112 * 1024 * 1024
        const val MAX_REPORT_BYTES = 128 * 1024 * 1024
    }
}
