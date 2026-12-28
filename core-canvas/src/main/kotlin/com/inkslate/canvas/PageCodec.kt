package com.inkslate.canvas

import java.nio.ByteBuffer
import java.util.zip.CRC32
import kotlinx.serialization.*
import kotlinx.serialization.cbor.Cbor

@OptIn(ExperimentalSerializationApi::class)
object PageCodec {
    private const val MAGIC = 0x494e4b53
    private const val VERSION = 1
    const val MAX_BYTES = 32 * 1024 * 1024
    private val cbor = Cbor { encodeDefaults = true }

    fun encode(scene: PageScene): ByteArray {
        val data = cbor.encodeToByteArray(scene)
        require(data.size <= MAX_BYTES - 16)
        return ByteBuffer.allocate(16 + data.size).putInt(MAGIC).putInt(VERSION).putInt(data.size)
            .putInt(CRC32().apply { update(data) }.value.toInt()).put(data).array()
    }

    fun decode(bytes: ByteArray): PageScene {
        require(bytes.size in 17..MAX_BYTES)
        val input = ByteBuffer.wrap(bytes)
        require(input.int == MAGIC && input.int == VERSION && input.int == bytes.size - 16)
        require(input.int == CRC32().apply { update(bytes,16,bytes.size-16) }.value.toInt())
        return cbor.decodeFromByteArray<PageScene>(bytes.copyOfRange(16,bytes.size))
    }
}
