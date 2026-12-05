package com.hearport.android

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

internal data class CalibrationBudget(val target: Int, val maximum: Int) {
    fun valid(reserve: Int): Boolean = reserve >= 0 && target > reserve && maximum <= 2000 && target <= maximum - 5
}

internal data class CalibrationChoice(
    val profileMask: Int, val reliable: Boolean, val budget: CalibrationBudget, val outputReserve: Int,
)

internal data class CalibrationFormat(val opus: Boolean, val bitrate: Int, val frameCount: Int) {
    init {
        require(if (opus) (bitrate == 192_000 || bitrate == 256_000) &&
            (frameCount == 120 || frameCount == 240 || frameCount == 480) else bitrate == 0 && frameCount == 120)
    }

    companion object {
        val PCM = CalibrationFormat(false, 0, 120)
        val DEFAULT_OPUS = CalibrationFormat(true, 256_000, 240)
    }
}

internal fun calibrationBudgets(maximum: Int, outputReserve: Int): List<CalibrationBudget> {
    if (maximum > 2000 || maximum <= outputReserve || outputReserve < 0) return emptyList()
    val caps = sortedSetOf(40, 60, 80, 100, 120, 160, 200, 300, 500, 750, 1000, 1500, 2000, maximum)
    return caps.filter { it in 5..maximum }.flatMap { cap ->
        listOf(cap * 2, cap * 3, (cap - 5) * 4).map { CalibrationBudget((it + 19) / 20 * 5, cap) }
    }.distinct().filter { it.valid(outputReserve) }
}

internal data class CalibrationMessage(
    val kind: Kind,
    val planId: Int,
    val goal: Int = 0,
    val phase: Int = 0,
    val index: Int = 0,
    val count: Int = 0,
    val profileMask: Int = 0,
    val reliable: Boolean = false,
    val seconds: Int = 30,
    val outputReserve: Int = 0,
    val completed: Int = 0,
    val total: Int = 0,
    val budget: CalibrationBudget = CalibrationBudget(0, 0),
    val firstSequence: Int = 0,
    val generation: Int = 0,
    val firstSourceFrame: Long = 0,
    val choices: List<CalibrationChoice> = emptyList(),
    val format: CalibrationFormat = CalibrationFormat.PCM,
) {
    enum class Kind { SETUP, ROUND, ACK, ANALYZE, SELECTION, PROGRESS, REQUEST, COMPLETE }

    fun encode(): ByteArray {
        validate()
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        fun mode(value: Boolean) = out.writeByte(if (value) 1 else 0)
        out.writeByte(if (goal == 0) 4 else 5)
        out.writeByte(kind.ordinal)
        out.writeInt(planId)
        if (goal != 0) out.writeByte(goal)
        when (kind) {
            Kind.SETUP, Kind.REQUEST -> {
                out.writeShort(seconds)
                out.writeShort(budget.maximum)
            }
            Kind.ROUND -> {
                listOf(phase, index, count, profileMask).forEach(out::writeByte)
                mode(reliable)
                out.writeByte(0)
                listOf(seconds, budget.target, budget.maximum, outputReserve).forEach(out::writeShort)
                out.writeInt(firstSequence)
                out.writeInt(generation)
                out.writeLong(firstSourceFrame)
            }
            Kind.ACK -> {
                out.writeByte(phase)
                out.writeByte(index)
            }
            Kind.SELECTION -> {
                out.writeShort(choices.size)
                for (choice in choices) {
                    out.writeByte(choice.profileMask)
                    mode(choice.reliable)
                    out.writeShort(choice.budget.target)
                    out.writeShort(choice.budget.maximum)
                    out.writeShort(choice.outputReserve)
                }
            }
            Kind.PROGRESS -> {
                out.writeShort(completed)
                out.writeShort(total)
            }
            Kind.ANALYZE, Kind.COMPLETE -> Unit
        }
        if (goal != 0 && (kind == Kind.ROUND || kind == Kind.SELECTION)) {
            mode(format.opus)
            out.writeInt(format.bitrate)
            out.writeShort(format.frameCount)
            if (kind == Kind.SELECTION) out.writeByte(phase)
        }
        return bytes.toByteArray()
    }

    private fun validate() {
        require(planId != 0 && goal in setOf(0, 1, 2, 4) && (goal != 0 || kind != Kind.COMPLETE))
        val validDuration = seconds == 30 || seconds == 60 || seconds == 120 || (goal != 0 && seconds == 15)
        val maxRounds = if (goal == 0) 10 else 16
        when (kind) {
            Kind.SETUP, Kind.REQUEST -> require(validDuration && (goal == 0 || seconds <= 60) && budget.maximum in 20..2000)
            Kind.ROUND -> {
                val sequence = Integer.toUnsignedLong(firstSequence)
                require(phase in 0..1 && count in 1..maxRounds && index in 1..count && generation != 0 && validDuration &&
                    budget.valid(outputReserve) && firstSourceFrame == sequence * 120 && sequence + seconds * 400L <= 0xffffffffL)
                require(if (goal != 0) profileMask == goal else if (phase == 0) profileMask == 0 else profileMask in 1..7)
            }
            Kind.ACK -> require(phase in 0..1 && index in 1..maxRounds)
            Kind.SELECTION -> {
                require(choices.size <= 3)
                var seen = 0
                for (choice in choices) {
                    require(choice.profileMask in 1..7 && seen and choice.profileMask == 0 && choice.budget.valid(choice.outputReserve))
                    seen = seen or choice.profileMask
                }
                if (goal != 0) require(phase in 0..1 && choices.size <= 1 && choices.all { it.profileMask == goal })
            }
            Kind.PROGRESS -> require(total in 1..256 && completed in 0..total)
            Kind.ANALYZE, Kind.COMPLETE -> Unit
        }
    }

    companion object {
        fun decode(bytes: ByteArray): CalibrationMessage {
            val input = ByteBuffer.wrap(bytes)
            fun u8(): Int {
                require(input.remaining() >= 1)
                return input.get().toInt() and 255
            }
            fun u16(): Int {
                require(input.remaining() >= 2)
                return input.short.toInt() and 0xffff
            }
            fun i32(): Int {
                require(input.remaining() >= 4)
                return input.int
            }
            fun i64(): Long {
                require(input.remaining() >= 8)
                return input.long
            }
            fun mode() = u8().also { require(it <= 1) } != 0

            val version = u8()
            require(version == 4 || version == 5)
            val kind = Kind.entries.getOrNull(u8()) ?: throw IllegalArgumentException("Invalid calibration message kind")
            val planId = i32()
            val goal = if (version == 5) u8().also { require(it != 0) } else 0
            var message = CalibrationMessage(kind, planId, goal)
            message = when (kind) {
                Kind.SETUP, Kind.REQUEST -> message.copy(seconds = u16(), budget = CalibrationBudget(0, u16()))
                Kind.ROUND -> {
                    val phase = u8()
                    val index = u8()
                    val count = u8()
                    val profileMask = u8()
                    val reliable = mode()
                    require(u8() == 0)
                    message.copy(phase = phase, index = index, count = count, profileMask = profileMask, reliable = reliable,
                        seconds = u16(), budget = CalibrationBudget(u16(), u16()), outputReserve = u16(),
                        firstSequence = i32(), generation = i32(), firstSourceFrame = i64())
                }
                Kind.ACK -> message.copy(phase = u8(), index = u8())
                Kind.SELECTION -> {
                    val count = u16()
                    require(count <= 3)
                    message.copy(choices = List(count) { CalibrationChoice(u8(), mode(), CalibrationBudget(u16(), u16()), u16()) })
                }
                Kind.PROGRESS -> message.copy(completed = u16(), total = u16())
                Kind.ANALYZE, Kind.COMPLETE -> message
            }
            if (goal != 0 && (kind == Kind.ROUND || kind == Kind.SELECTION)) {
                val format = CalibrationFormat(mode(), i32(), u16())
                message = message.copy(format = format, phase = if (kind == Kind.SELECTION) u8() else message.phase)
            }
            require(!input.hasRemaining())
            message.validate()
            return message
        }
    }
}
