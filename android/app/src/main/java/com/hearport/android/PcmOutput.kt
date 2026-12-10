package com.hearport.android

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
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
    private val playoutClock = PcmPlayoutClock(targetMs, maximumMs)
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
        while (!closed) {
            if (!started && blocks.size < target) {
                lock.wait()
                continue
            }
            val seq = next ?: return null
            val now = System.nanoTime()
            val block = blocks[seq]?.takeIf { it.expiresAt > now }
            if (reset) {
                playoutClock.reset()
                last.fill(0f)
                misses = 0
                correction = 0
                reset = false
            }
            // AudioTrack can request several blocks immediately as its buffer fills.
            // Only treat a missing block as lost after its source time has arrived.
            val waitNs = if (block == null) playoutClock.missingWait(now) else 0L
            if (waitNs > 0L) {
                lock.wait(waitNs / 1_000_000, (waitNs % 1_000_000).toInt())
                continue
            }
            blocks.remove(seq)
            started = true
            next = seq + 1
            playoutClock.advance(now, block?.expiresAt ?: Long.MAX_VALUE)
            return renderBlock(block, seq)
        }
        null
    }

    private fun renderBlock(block: AudioBlock?, sequence: Int): FloatArray {
        if (block == null) {
            underruns.incrementAndGet()
            misses++
            val gap = if (misses == 1) pcmGap(last) else FloatArray(AUDIO_FRAMES * 2)
            if (misses >= capacity) {
                started = false
                next = blocks.keys.minByOrNull { it - sequence }
                reset = true
            }
            return gap
        }
        val samples = if (misses > 0) fadeInPcm(block.samples) else block.samples
        misses = 0
        last = samples
        // Make occasional single-frame corrections to keep the source and
        // output clocks from steadily draining or filling the jitter buffer.
        val error = blocks.size - target
        correction = if (abs(error) > 2) (correction + error).coerceIn(-32, 32) else 0
        val frames = when {
            correction >= 32 -> AUDIO_FRAMES - 1
            correction <= -32 -> AUDIO_FRAMES + 1
            else -> AUDIO_FRAMES
        }
        if (frames == AUDIO_FRAMES) return samples
        correction = 0
        return FloatArray(frames * 2) { index ->
            val source = (index / 2) * (AUDIO_FRAMES - 1f) / (frames - 1)
            val lower = source.toInt()
            val channel = index % 2
            val a = samples[lower * 2 + channel]
            val b = samples[(lower + 1).coerceAtMost(AUDIO_FRAMES - 1) * 2 + channel]
            a + (b - a) * (source - lower)
        }
    }

    private fun run() {
        var track: AudioTrack? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val audio = openPcmTrack()
            track = audio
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

private fun openPcmTrack(): AudioTrack {
    val minimum = AudioTrack.getMinBufferSize(
        SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT,
    )
    check(minimum > 0) { "Stereo Float32 output is unavailable" }
    val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(minimum.coerceAtLeast(4 * 960))
        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
    try {
        check(track.state == AudioTrack.STATE_INITIALIZED) { "Could not initialize audio output" }
        // The minimum allocation size can be much larger than the queue needed during playback.
        val queue = track.setBufferSizeInFrames(SAMPLE_RATE * 30 / 1000)
        if (Build.VERSION.SDK_INT >= 31 && queue > 0) track.setStartThresholdInFrames(queue)
        return track
    } catch (failure: Exception) {
        track.release()
        throw failure
    }
}

internal fun outputReserveMs(): Int {
    val track = openPcmTrack()
    return try { ((track.bufferSizeInFrames + 47) / 48).coerceAtLeast(10) }
    finally { track.release() }
}
