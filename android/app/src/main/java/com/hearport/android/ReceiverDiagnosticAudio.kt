package com.hearport.android

import java.util.BitSet

internal class DiagnosticRecords(private val stream: Int) {
    private var pending = ByteArray(0)
    var generation = 0
        private set

    fun append(bytes: ByteArray, consume: (ByteArray) -> Unit) {
        pending += bytes
        var offset = 0
        if (generation == 0) {
            if (pending.size < 8) return
            require(pending.i32(0) == stream)
            generation = pending.i32(4)
            require(generation != 0)
            offset = 8
        }
        while (pending.size - offset >= 2) {
            val length = pending.u16(offset)
            require(length in 33..1024)
            if (pending.size - offset < length + 2) break
            val packet = pending.copyOfRange(offset + 2, offset + 2 + length)
            require(packet.i32(0) == stream && packet.i32(4) == generation)
            consume(packet)
            offset += length + 2
        }
        pending = pending.copyOfRange(offset, pending.size)
    }

    fun finish() { require(generation != 0 && pending.isEmpty()) }
}

internal data class MusicRound(
    val index: Int, val count: Int, val seconds: Int, val reliable: Boolean,
    val first: Int, val generation: Int, val profile: Int, val repeat: Int,
    val frames: Int, val bitrate: Int, val lookahead: Int,
) {
    val compression get() = count == 32
    val encoding get() = when (bitrate) { 192_000 -> AudioEncoding.Opus192; 256_000 -> AudioEncoding.Opus256; else -> AudioEncoding.Pcm }
    val kind get() = when (profile) { 0 -> 0; 1 -> 6; else -> 5 }
    val codec get() = when (profile) { 0 -> "float_pcm"; 1 -> "pcm16"; else -> "opus" }

    fun valid(packet: ByteArray): Boolean {
        val sequence = packet.i32(8)
        return packet.i32(4) == generation && packet.u16(12) == frames && packet.u16(14) == kind &&
            sequence in first until first + seconds * 400 && (sequence - first) % (frames / 120) == 0 &&
            packet.i64(24) == sequence.toLong() * 120 &&
            when (kind) { 0 -> packet.size == 992; 6 -> packet.size == 512; else -> packet.size in 33..1024 }
    }

    companion object {
        fun decode(data: ByteArray): MusicRound {
            require((data.size == 24 && data[0] == 4.toByte()) ||
                (data.size == 16 && data[0] == 3.toByte()))
            val compression = data.size == 24
            val count = if (compression) 32 else 8
            val index = data[1].toInt()
            val policy = data[3].toInt()
            val seconds = data.u16(4)
            val profile = data[6].toInt()
            val repeat = if (compression) data[7].toInt() else 1
            val first = data.i32(8)
            val generation = data.i32(12)
            require(index in 1..count && data[2].toInt() == count && seconds in 60..300 &&
                generation != 0 && first == (index - 1) * seconds * 400)
            if (!compression) {
                require(policy == intArrayOf(0, 2, 3, 1, 1, 3, 2, 0)[index - 1] &&
                    profile == 0 && data[7] == 0.toByte())
                return MusicRound(index, count, seconds, policy and 1 != 0, first, generation, 0, 1, 120, 0, 0)
            }
            require(profile in 0..7 && repeat in 1..2 && policy in 2..3 && data.u16(22) == 0)
            val frames = data.u16(16)
            val bitrate = data.u16(18)
            val lookahead = data.u16(20)
            require(frames == intArrayOf(120, 120, 120, 240, 480, 120, 240, 480)[profile] &&
                bitrate == intArrayOf(0, 0, 192, 192, 192, 256, 256, 256)[profile] &&
                (if (profile < 2) lookahead == 0 else lookahead <= 960))
            return MusicRound(index, count, seconds, policy and 1 != 0, first, generation, profile, repeat,
                frames, bitrate * 1000, lookahead)
        }
    }
}

internal class MusicStats(val round: MusicRound, private val started: Long) {
    val seen = BitSet(round.seconds * 48_000 / round.frames)
    val coverage = BitSet(round.seconds * 400)
    var packets = 0
    var received = 0
    var wireBytes = 0
    var invalid = 0
    var late = 0
    private var failures = 0
    private var plc = 0
    private var decodeCount = 0
    private var decodeTotal = 0L
    private var decodeMax = 0L
    private val decodeSamples = ArrayList<Long>()

    fun decoded(time: Long, lostFrames: Int, success: Boolean) {
        if (lostFrames > 0) {
            plc += lostFrames
            return
        }
        decodeCount++
        if (!success) failures++
        decodeTotal += time
        decodeMax = maxOf(time, decodeMax)
        if (decodeSamples.size < 1024) decodeSamples += time
    }

    fun summary(stream: Int, complete: Boolean, now: Long, budget: PlaybackProfile): String {
        val slots = round.seconds * 400
        val admitted = coverage.cardinality() * 120
        var longest = 0
        var missingAt = coverage.nextClearBit(0)
        while (missingAt < slots) {
            val next = coverage.nextSetBit(missingAt).takeIf { it >= 0 } ?: slots
            longest = maxOf(longest, next - missingAt)
            missingAt = coverage.nextClearBit(next)
        }
        val ordered = decodeSamples.sorted()
        fun percentile(p: Int) = if (ordered.isEmpty()) "null" else
            ordered[((ordered.size * p + 99) / 100 - 1)].toString()
        val finished = complete && now - started >= round.seconds * 1_000_000_000L
        val transport = if (round.reliable) "reliable_stream" else "datagram"
        return """{"event":"compression_summary","source":"real","side":"receiver","stream_id":${stream.toUInt()},"round":${round.index},"profile":${round.profile},"repeat":${round.repeat},"transport":"$transport","codec":"${round.codec}","bitrate":${round.bitrate},"frame_count":${round.frames},"duration_seconds":${round.seconds},"sample_rate":48000,"target_ms":${budget.targetMs},"maximum_ms":${budget.maximumMs},"output_reserve_ms":${budget.outputReserveMs},"codec_lookahead_frames":${round.lookahead},"complete":${if (finished) 1 else 0},"packets":$packets,"received":$received,"wire_bytes":$wireBytes,"decoded_admitted_frames":$admitted,"missing_frames":${slots * 120 - admitted},"longest_missing_source_frames":${longest * 120},"longest_missing_ms":${longest * 2.5},"missing_measurement_source":"decoder_admission","late_packets":$late,"invalid_packets":$invalid,"decode_failures":$failures,"plc_frames":$plc,"decode_count":$decodeCount,"decode_ns":$decodeTotal,"decode_p50_ns":${percentile(50)},"decode_p95_ns":${percentile(95)},"decode_p99_ns":${percentile(99)},"decode_max_ns":$decodeMax}"""
    }
}

internal class NetworkProbe(private val rounds: List<Round>) {
    data class Round(val payload: Int, val rate: Int, val variant: Int, val reliable: Boolean,
                     val repeat: Int, val first: Int, val firstFrame: Long) {
        val count get() = rate * 30
        val frames get() = 48_000 / rate
        val observed = BitSet(count)
        var received = 0
        var wrongSize = 0
        var anchor: Long? = null
        var cursor = 0
        val playable = BitSet(count)
        val repaired = BitSet(count)
    }

    data class Feedback(val generation: Int, val sequence: Int, val source: Long, val bufferedMs: Int)

    private var current: Round? = null
    private var generation = 0
    private var newest = 0
    private val playback = StringBuilder()
    private val heartbeat = StringBuilder()
    private var nextSample = 0L
    private var nextHeartbeat = 0L
    private var previousCursor = 0

    val roundNumber get() = current?.let { rounds.indexOf(it) + 1 } ?: 0
    val roundCount get() = rounds.size

    fun receive(packet: ByteArray, capture: Long?, now: Long, reliable: Boolean, profile: PlaybackProfile): Boolean {
        val sequence = packet.i32(8)
        val round = rounds.lastOrNull { sequence >= it.first } ?: return false
        val index = sequence - round.first
        val packetGeneration = packet.i32(4)
        val kind = packet.u16(14)
        if (index >= round.count || packetGeneration == 0 || (kind != 4 && !(kind == 2 && reliable)) ||
            reliable != round.reliable) {
            return false
        }
        round.received++
        round.observed.set(index)
        if (packet.size != round.payload || packet.u16(12) != round.frames ||
            packet.i64(24) != round.firstFrame + index.toLong() * round.frames) {
            round.wrongSize++
            return true
        }
        if (generation != 0 && packetGeneration - generation < 0) return true
        if (current !== round) {
            current = round
            previousCursor = 0
        }
        if (packetGeneration != generation || sequence - newest > 0) newest = sequence
        generation = packetGeneration
        if (capture != null) {
            if (round.anchor == null) round.anchor = capture - index.toLong() * 1_000_000_000L / round.rate
            val target = (profile.targetMs - profile.outputReserveMs).coerceAtLeast(1) * 1_000_000L
            val playoutAt = requireNotNull(round.anchor) + index.toLong() * 1_000_000_000L / round.rate + target
            if (now <= playoutAt && now < capture + (profile.maximumMs - profile.outputReserveMs) * 1_000_000L &&
                index >= round.cursor && !round.playable[index]) {
                round.playable.set(index)
                if (kind == 2) round.repaired.set(index)
            }
        }
        return true
    }

    fun tick(now: Long, profile: PlaybackProfile): Feedback? {
        if (now >= nextHeartbeat) {
            if (nextHeartbeat != 0L) heartbeat.appendLine("$now\t$nextHeartbeat")
            nextHeartbeat = if (nextHeartbeat == 0L) now + 100_000_000L else
                nextHeartbeat + ((now - nextHeartbeat) / 100_000_000L + 1) * 100_000_000L
        }
        val round = current ?: return null
        val anchor = round.anchor ?: return null
        val target = (profile.targetMs - profile.outputReserveMs).coerceAtLeast(1)
        val available = (now - anchor - target * 1_000_000L).coerceIn(0, 30_000_000_000L)
        round.cursor = maxOf(round.cursor, (available * round.rate / 1_000_000_000).toInt())
        val bufferedFrames = ((round.playable.nextClearBit(round.cursor) - round.cursor) * round.frames)
        if (now >= nextSample && round.cursor > previousCursor) {
            val played = round.playable.get(previousCursor, round.cursor).cardinality() * round.frames
            val concealed = (round.cursor - previousCursor) * round.frames - played
            val source = round.firstFrame + round.cursor.toLong() * round.frames
            playback.appendLine("$roundNumber\t$now\t$source\t$bufferedFrames\t${profile.targetMs}\t0\t$played\t$concealed\t0\t${profile.targetMs}\t${round.repaired.cardinality()}\t0")
            previousCursor = round.cursor
            nextSample = now + 40_000_000L
        }
        if (!round.reliable) return null
        return Feedback(generation, newest, round.firstFrame + round.cursor.toLong() * round.frames, bufferedFrames / 48)
    }

    fun reportRounds(): String = buildString {
        appendLine("probe_plan=coordinated_manifest_v4")
        appendLine("recovery_seconds=5")
        appendLine("consumer=android_fixed_source_clock")
        appendLine("\nnetwork_probe_rounds_v4")
        appendLine("round\ttransport\trepeat\tvariant\tseconds\tpayload_bytes\tpackets_per_second\tburst_packets\tfirst_sequence\tplanned\treceived\tunique\tduplicates\tnot_received\twrong_size\tcontroller\trepair\tcorrection_percent")
        rounds.forEachIndexed { index, round ->
            val transport = if (round.reliable) "reliable_stream" else "datagram"
            val unique = round.observed.cardinality()
            appendLine("${index + 1}\t$transport\t${round.repeat}\t${round.variant}\t30\t${round.payload}\t${round.rate}\t1\t${round.first}\t${round.count}\t${round.received}\t$unique\t${round.received - unique}\t${round.count - unique}\t${round.wrongSize}\t2\t0\t5")
        }
    }

    fun reportPlayback(): String = buildString {
        appendLine("\nnetwork_probe_playback_v1")
        appendLine("round\tat_ns\tplayed_source_frame\tbuffered_frames\ttarget_ms\tcorrection\tplayed_frames\tconcealed_frames\tskipped_frames\tmaximum_age_ms\trepaired_packets\twaiting_frames")
        append(playback)
        appendLine("\nnetwork_probe_heartbeat_v1")
        appendLine("at_ns\tscheduled_at_ns")
        append(heartbeat)
    }

    companion object {
        fun decode(data: ByteArray): NetworkProbe {
            require(data.size == 4 + 40 * 12 && data[0] == 3.toByte() && data[1] == 40.toByte() &&
                data[2] == 30.toByte() && data[3] == 5.toByte())
            val sizes = intArrayOf(992, 512, 112, 192, 352, 92, 152, 272, 112, 112)
            val rates = intArrayOf(400, 400, 400, 200, 100, 400, 200, 100, 200, 100)
            val seen = HashSet<Triple<Int, Int, Boolean>>()
            var first = 0
            val rounds = (4 until data.size step 12).mapIndexed { index, offset ->
                val payload = data.u16(offset)
                val rate = data.u16(offset + 2)
                val variant = data[offset + 5].toInt()
                val reliable = data[offset + 6].toInt()
                val repeat = data[offset + 7].toInt()
                require(variant in sizes.indices && payload == sizes[variant] && rate == rates[variant] &&
                    data[offset + 4] == 1.toByte() && reliable in 0..1 && repeat in 1..2 &&
                    data[offset + 8] == 2.toByte() && data[offset + 9] == 0.toByte() &&
                    data[offset + 10] == 5.toByte() && data[offset + 11] == 0.toByte() &&
                    seen.add(Triple(repeat, variant, reliable != 0)))
                Round(payload, rate, variant, reliable != 0, repeat, first, index * 1_440_000L)
                    .also { first += it.count }
            }
            return NetworkProbe(rounds)
        }
    }
}
