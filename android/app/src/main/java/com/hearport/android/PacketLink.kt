package com.hearport.android

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

internal interface PacketLink : Closeable {
    val identity: String? get() = null
    fun receive(waitMs: Int): ByteArray?
    fun send(packet: ByteArray)
}

internal class UdpLink(computer: Computer) : PacketLink {
    private val address = computer.address()
    private val socket = DatagramSocket().apply {
        try { connect(address) } catch (e: Exception) { close(); throw e }
    }
    private val data = ByteArray(65_535)

    override fun receive(waitMs: Int): ByteArray? = try {
        socket.soTimeout = waitMs.coerceAtLeast(1)
        val packet = DatagramPacket(data, data.size)
        socket.receive(packet)
        data.copyOf(packet.length)
    } catch (_: SocketTimeoutException) {
        null
    }

    override fun send(packet: ByteArray) = socket.send(DatagramPacket(packet, packet.size, address))
    override fun close() = socket.close()
}

internal class Accessories(private val context: Context) {
    private val usb = context.getSystemService(UsbManager::class.java)

    fun current(): UsbAccessory? = usb.accessoryList?.firstOrNull {
        it.manufacturer == "HearPort" && it.model == "HearPort Audio"
    }

    fun authorized(accessory: UsbAccessory) = usb.hasPermission(accessory)

    fun request(accessory: UsbAccessory) {
        val action = Intent(PERMISSION).setPackage(context.packageName)
        val pending = PendingIntent.getBroadcast(context, 0, action, PendingIntent.FLAG_IMMUTABLE)
        usb.requestPermission(accessory, pending)
    }

    fun open(accessory: UsbAccessory): PacketLink {
        val descriptor = usb.openAccessory(accessory) ?: throw IOException("Could not open USB accessory")
        return try { UsbLink(descriptor) } catch (e: Exception) { descriptor.close(); throw e }
    }

    companion object { const val PERMISSION = "com.hearport.android.USB_PERMISSION" }
}

private class UsbLink(descriptor: ParcelFileDescriptor) : PacketLink {
    private val input: ParcelFileDescriptor.AutoCloseInputStream
    private val output: ParcelFileDescriptor.AutoCloseOutputStream
    private val incoming = ArrayBlockingQueue<ByteArray>(64)
    private val outgoing = ArrayBlockingQueue<QueuedPacket>(40)
    private val failure = AtomicReference<Exception?>()
    private val peer = AtomicReference<String?>()
    private val reader: Thread
    private val writer: Thread
    @Volatile private var closed = false

    init {
        val outputDescriptor = try { descriptor.dup() } catch (e: IOException) { descriptor.close(); throw e }
        input = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        output = ParcelFileDescriptor.AutoCloseOutputStream(outputDescriptor)
        reader = thread(name = "HearPort USB read") { readFrames() }
        writer = thread(name = "HearPort USB write") { writeFrames() }
    }

    override val identity: String? get() = peer.get()

    private fun readFrames() {
        val headerBytes = byteArrayOf(0x48, 0x50, 0x55, 0x51, 1)
        var buffer = ByteArray(0)
        val transfer = ByteArray(16_384)
        try {
            while (!closed) {
                val count = input.read(transfer)
                if (count < 0) throw EOFException("USB disconnected")
                if (count == 0) continue
                buffer += transfer.copyOf(count)
                var offset = 0
                while (buffer.size - offset >= 8) {
                    if (headerBytes.indices.any { buffer[offset + it] != headerBytes[it] }) {
                        throw IOException("Invalid HPUQ header")
                    }
                    val flags = buffer[offset + 5].toInt() and 0xff
                    val length = ((buffer[offset + 6].toInt() and 0xff) shl 8) or
                        (buffer[offset + 7].toInt() and 0xff)
                    if (length == 0 || flags !in 0..1 || (flags == 1 && length != 64)) {
                        throw IOException("Invalid HPUQ frame")
                    }
                    if (buffer.size - offset < 8 + length) break
                    val data = buffer.copyOfRange(offset + 8, offset + 8 + length)
                    if (flags == 1) {
                        val id = data.decodeToString().lowercase()
                        if (!id.matches(Regex("[0-9a-f]{64}")) || !peer.compareAndSet(null, id)) {
                            throw IOException("Invalid USB computer identity")
                        }
                    } else {
                        if (peer.get() == null || !incoming.offer(data)) {
                            throw IOException("USB receive queue is unavailable")
                        }
                    }
                    offset += 8 + length
                }
                buffer = buffer.copyOfRange(offset, buffer.size)
            }
        } catch (e: Exception) {
            if (!closed) failure.compareAndSet(null, e)
        }
    }

    private fun writeFrames() {
        try {
            while (!closed) {
                val next = outgoing.poll(20, TimeUnit.MILLISECONDS) ?: continue
                if (System.nanoTime() - next.queuedAt > 100_000_000) throw IOException("USB send deadline exceeded")
                val packet = next.bytes
                val frame = ByteBuffer.allocate(8 + packet.size).putInt(0x48505551).put(1.toByte())
                    .put(0.toByte()).putShort(packet.size.toShort()).put(packet).array()
                output.write(frame)
            }
        } catch (e: Exception) {
            if (!closed) failure.compareAndSet(null, e)
        }
    }

    override fun receive(waitMs: Int): ByteArray? {
        failure.get()?.let { throw IOException(it.message, it) }
        return incoming.poll(waitMs.toLong(), TimeUnit.MILLISECONDS).also {
            failure.get()?.let { error -> throw IOException(error.message, error) }
        }
    }

    override fun send(packet: ByteArray) {
        failure.get()?.let { throw IOException(it.message, it) }
        if (closed || !outgoing.offer(QueuedPacket(packet, System.nanoTime()))) {
            throw IOException("USB send queue is full")
        }
    }

    override fun close() {
        closed = true
        reader.interrupt()
        writer.interrupt()
        runCatching { input.close() }
        runCatching { output.close() }
    }

    private data class QueuedPacket(val bytes: ByteArray, val queuedAt: Long)
}
