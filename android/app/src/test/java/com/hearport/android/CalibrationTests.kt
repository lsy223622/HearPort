package com.hearport.android

import java.nio.ByteBuffer
import org.junit.Test

class CalibrationTests {
    @Test fun wireFixtures() {
        val request = byteArrayOf(5, 6, 1, 2, 3, 4, 2, 0, 15, 1, 44)
        val message = CalibrationMessage(
            kind = CalibrationMessage.Kind.REQUEST, planId = 0x01020304, goal = 2,
            seconds = 15, budget = CalibrationBudget(0, 300),
        )
        check(message.encode().contentEquals(request))
        check(CalibrationMessage.decode(request) == message)
        val selection = byteArrayOf(5, 4, 0, 0, 0, 7, 2, 0, 1, 2, 1, 0, 90, 0, -106, 0, 11, 1, 0, 2, -18, 0, 1, -32, 1)
        val selected = CalibrationMessage.decode(selection)
        check(selected.phase == 1 && selected.format == CalibrationFormat(true, 192_000, 480))
        check(selected.choices.single() == CalibrationChoice(2, true, CalibrationBudget(90, 150), 11))
        check(selected.encode().contentEquals(selection))
        for (length in selection.indices) {
            check(runCatching { CalibrationMessage.decode(selection.copyOf(length)) }.exceptionOrNull() is IllegalArgumentException)
        }
        check(runCatching { CalibrationMessage.decode(selection + 0.toByte()) }.exceptionOrNull() is IllegalArgumentException)
        check(runCatching { selected.copy(goal = 1).encode() }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun pairedRecommendations() {
        val search = AdaptiveCalibrationSearch(goal = 2, maximum = 300, reserve = 11, preferredReliable = true)
        val observed = mutableListOf<AdaptiveParameters>()
        while (true) {
            val parameters = search.next() ?: break
            observed += parameters
            check(observed.size <= 14)
            search.record(parameters, CalibrationMeasurement(true, 0.0, 0.0, 90.0, 1), search.validating)
        }
        check(observed.take(4).map { it.reliable } == listOf(false, true, true, false))
        check(observed[4].format == CalibrationFormat(true, 256_000, 120))
        check(search.selected?.reliable == true)
        check(search.transportComparison == "similar")
        check(search.observations.filter { it.validation }.map { it.parameters } == List(2) { search.selected })
    }

    @Test fun incompleteWindowsCannotApply() {
        check(!adaptiveSession(truncateValidation = true).recommendations.single().canApply)
    }

    @Test fun twoCompleteWindowsCanApply() {
        check(adaptiveSession(truncateValidation = false).recommendations.single().canApply)
    }

    @Test fun legacyCalibrationMergesEquivalentProfilesAndValidatesTwice() {
        val setup = CalibrationMessage(CalibrationMessage.Kind.SETUP, 8, budget = CalibrationBudget(0, 40))
        val session = CalibrationSession(setup, 11, false)
        var now = 1_000_000_000L
        fun playRound(index: Int, count: Int, choice: CalibrationChoice) {
            val firstSequence = (index - 1) * 12_000
            val round = setup.copy(kind = CalibrationMessage.Kind.ROUND, phase = if (index > 4) 1 else 0,
                index = index, count = count, profileMask = choice.profileMask, reliable = choice.reliable,
                budget = choice.budget, outputReserve = 11, generation = index,
                firstSequence = firstSequence, firstSourceFrame = firstSequence * 120L)
            session.begin(CalibrationMessage.decode(round.encode()), now)
            sendPackets(session, round, now, 12_000)
            now += 31_000_000_000L
        }
        for (index in 1..4) playRound(index, 4, CalibrationChoice(0, index in 2..3, CalibrationBudget(20, 40), 11))
        val selected = session.analyze(now).choices.single()
        check(selected.profileMask == 7)
        for (index in 5..6) playRound(index, 6, selected)
        val result = session.finish(now, true)
        check(result.complete && result.recommendations.size == 3 && result.recommendations.all { it.canApply })
        check(result.reportSections.contains("calibration_validation_v1"))
    }

    private fun adaptiveSession(truncateValidation: Boolean): CalibrationResult {
        val session = CalibrationSession(CalibrationMessage(CalibrationMessage.Kind.SETUP, 7, goal = 2,
            seconds = 15, budget = CalibrationBudget(0, 300)), 11, false)
        var now = 1_000_000_000L
        var index = 0
        while (true) {
            val selection = session.analyze(now)
            val choice = selection.choices.singleOrNull() ?: break
            index++
            val start = (index - 1) * 12_000
            val frames = selection.format.frameCount
            val round = selection.copy(kind = CalibrationMessage.Kind.ROUND, index = index, count = 16,
                profileMask = 2, reliable = choice.reliable, budget = choice.budget, outputReserve = 11,
                generation = index, firstSequence = start, firstSourceFrame = start * 120L, choices = emptyList(),
                seconds = if (selection.phase == 0) 15 else 30)
            check(session.begin(round, now).kind == CalibrationMessage.Kind.ACK)
            val slices = frames / 120
            val truncated = truncateValidation && index == 14
            val windowPackets = if (truncated) 1 else round.seconds * 400 / slices
            sendPackets(session, round, now, windowPackets)
            now += if (truncated) 100_000_000L else round.seconds * 1_000_000_000L + 500_000_000L
            check(index <= 14)
        }
        check(index == 14)
        return session.finish(now, true)
    }

    private fun sendPackets(session: CalibrationSession, round: CalibrationMessage, now: Long, count: Int) {
        val frames = round.format.frameCount
        val slices = frames / 120
        val payload = if (round.format.opus) round.format.bitrate * frames / 384_000 else 960
        for (packet in 0 until count) {
            val sequence = round.firstSequence + packet * slices
            val captured = now + packet * slices * 2_500_000L
            val bytes = ByteBuffer.allocate(32 + payload).putInt(round.planId).putInt(round.generation).putInt(sequence)
                .putShort(frames.toShort()).putShort(4).putLong(captured).putLong(sequence * 120L).array()
            session.receive(bytes, captured, captured + 5_000_000L)
        }
    }
}
