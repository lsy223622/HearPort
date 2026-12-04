package com.hearport.android

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

internal const val AUDIO_FRAMES = 120
internal const val AUDIO_BYTES = 968
internal const val SAMPLE_RATE = 48_000

internal data class AudioBlock(val sequence: Int, val samples: FloatArray, val expiresAt: Long = Long.MAX_VALUE)

internal class PcmOutput(
    private val targetMs: Int,
    private val maximumMs: Int,
    private val failed: (Exception) -> Unit,
) : Closeable {
    private val target = (targetMs * 2 + 4) / 5
    private val capacity = (maximumMs * 2 + 4) / 5
    private val lock = Object()
    private val blocks = HashMap<Int, AudioBlock>()
    private var next: Int? = null
    private var started = false
    private var reset = false
    private var last = FloatArray(AUDIO_FRAMES * 2)
    private var misses = 0
    private var correction = 0
    @Volatile private var closed = false
    val underruns = AtomicInteger()
    val received = AtomicInteger()
    val rendered = AtomicInteger()
    val bufferedMs: Int get() = synchronized(lock) { blocks.size * 5 / 2 }
    private val thread = thread(name = "HearPort audio") { run() }

    fun push(block: AudioBlock) {
        synchronized(lock) {
            if (closed || block.expiresAt <= System.nanoTime()) return
            val cursor = next
            if (cursor == null) next = block.sequence
            else {
                val ahead = block.sequence - cursor
                if (ahead < 0) {
                    if (started || ahead < -capacity) return
                    next = block.sequence
                } else if (ahead >= capacity) {
                    blocks.clear()
                    next = block.sequence
                    started = false
                    reset = true
                }
            }
            if (blocks.putIfAbsent(block.sequence, block) == null) received.incrementAndGet()
            lock.notifyAll()
        }
    }

    private fun nextBlock(): FloatArray? = synchronized(lock) {
        while (!closed && !started && blocks.size < target) lock.wait(100)
        if (closed) return null
        started = true
        if (reset) {
            last.fill(0f)
            misses = 0
            reset = false
        }
        val seq = next ?: return null
        next = seq + 1
        val block = blocks.remove(seq)?.takeIf { it.expiresAt > System.nanoTime() }
        if (block == null) {
            underruns.incrementAndGet()
            misses++
            if (misses >= capacity) {
                started = false
                val pending = blocks.keys.minByOrNull { it - seq }
                next = pending
                last = FloatArray(AUDIO_FRAMES * 2)
                misses = 0
            }
            return FloatArray(AUDIO_FRAMES * 2) { index ->
                last[index] * (1f - index / (AUDIO_FRAMES * 2f)) * (if (misses == 1) 1f else 0f)
            }
        }
        misses = 0
        last = block.samples
        // Make occasional single-frame corrections to keep the source and
        // output clocks from steadily draining or filling the jitter buffer.
        val error = blocks.size - target
        correction = if (abs(error) > 2) (correction + error).coerceIn(-32, 32) else 0
        val frames = when {
            correction >= 32 -> AUDIO_FRAMES - 1
            correction <= -32 -> AUDIO_FRAMES + 1
            else -> AUDIO_FRAMES
        }
        if (frames == AUDIO_FRAMES) return block.samples
        correction = 0
        FloatArray(frames * 2) { index ->
            val source = (index / 2) * (AUDIO_FRAMES - 1f) / (frames - 1)
            val lower = source.toInt()
            val channel = index % 2
            val a = block.samples[lower * 2 + channel]
            val b = block.samples[(lower + 1).coerceAtMost(AUDIO_FRAMES - 1) * 2 + channel]
            a + (b - a) * (source - lower)
        }
    }

    private fun run() {
        var track: AudioTrack? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val minimum = minimumOutputBytes()
            check(minimum > 0) { "Stereo Float32 output is unavailable" }
            val audio = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minimum.coerceAtLeast(4 * 960))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
            track = audio
            check(audio.state == AudioTrack.STATE_INITIALIZED) { "Could not initialize audio output" }
            audio.play()
            while (!closed) {
                val samples = nextBlock() ?: break
                var offset = 0
                while (!closed && offset < samples.size) {
                    val count = audio.write(samples, offset, samples.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    if (count < 0) throw IOException("Audio output failed ($count)")
                    if (count == 0) Thread.sleep(1) else offset += count
                }
                if (offset == samples.size) rendered.incrementAndGet()
            }
        } catch (e: Exception) {
            if (!closed) failed(e)
        } finally {
            track?.let {
                runCatching { it.pause() }
                runCatching { it.flush() }
                it.release()
            }
        }
    }

    override fun close() {
        synchronized(lock) { closed = true; lock.notifyAll() }
        thread.interrupt()
        thread.join(250)
    }
}

internal fun pcmBlock(payload: ByteArray, offset: Int, sequence: Int, expiresAt: Long = Long.MAX_VALUE): AudioBlock {
    val data = ByteBuffer.wrap(payload, offset, AUDIO_FRAMES * 8).order(ByteOrder.LITTLE_ENDIAN)
    val samples = FloatArray(AUDIO_FRAMES * 2) { data.float.let { if (it.isFinite()) it.coerceIn(-1f, 1f) else 0f } }
    return AudioBlock(sequence, samples, expiresAt)
}

private fun minimumOutputBytes() = AudioTrack.getMinBufferSize(
    SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT,
)

internal fun outputReserveMs(): Int = ((minimumOutputBytes() + 383) / 384).coerceAtLeast(10)
