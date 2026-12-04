package com.hearport.android

internal object NativeQuic {
    init { System.loadLibrary("hearport_android") }

    @JvmStatic external fun open(): Long
    @JvmStatic external fun free(handle: Long)
    @JvmStatic external fun tick(handle: Long): Int
    @JvmStatic external fun peerCertificate(handle: Long): ByteArray
    @JvmStatic external fun acceptPacket(handle: Long, input: ByteArray)
    @JvmStatic external fun nextPacket(handle: Long): ByteArray?
    @JvmStatic external fun readableStreams(handle: Long): LongArray
    @JvmStatic external fun readStream(handle: Long, stream: Long): ByteArray?
    @JvmStatic external fun writeControl(handle: Long, input: ByteArray, offset: Int): Int
    @JvmStatic external fun readDatagram(handle: Long): ByteArray?
    @JvmStatic external fun end(handle: Long)
    @JvmStatic external fun beginPairing(pin: ByteArray, spki: ByteArray, point: ByteArray): Long
    @JvmStatic external fun finishPairing(handle: Long, peer: ByteArray): ByteArray?
    @JvmStatic external fun verifyPairing(handle: Long, confirmation: ByteArray): Boolean
    @JvmStatic external fun freePairing(handle: Long)
    @JvmStatic external fun openOpus(): Long
    @JvmStatic external fun decodeOpus(handle: Long, input: ByteArray, frames: Int): FloatArray?
    @JvmStatic external fun freeOpus(handle: Long)
}
