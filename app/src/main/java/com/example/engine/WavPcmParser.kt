package com.example.engine

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class WavPcmData(
    val sampleRate: Int,
    val channelCount: Int,
    val bitsPerSample: Int,
    val pcmBytes: ByteArray
) {
    val bytesPerFrame: Int
        get() = (channelCount * (bitsPerSample / 8)).coerceAtLeast(1)

    val frameCount: Int
        get() = pcmBytes.size / bytesPerFrame

    val durationMs: Long
        get() = if (sampleRate > 0) (frameCount * 1000L) / sampleRate else 0L

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WavPcmData) return false
        return sampleRate == other.sampleRate &&
            channelCount == other.channelCount &&
            bitsPerSample == other.bitsPerSample &&
            pcmBytes.contentEquals(other.pcmBytes)
    }

    override fun hashCode(): Int {
        var result = sampleRate
        result = 31 * result + channelCount
        result = 31 * result + bitsPerSample
        result = 31 * result + pcmBytes.contentHashCode()
        return result
    }
}

/**
 * Lightweight, bounds-checked parser for uncompressed 16-bit PCM WAV resources so built-in
 * chimes can play directly via [android.media.AudioTrack] (MODE_STATIC) with zero codec overhead.
 */
object WavPcmParser {

    fun parse(inputStream: InputStream): WavPcmData? =
        parse(inputStream.readBytes())

    fun parse(bytes: ByteArray): WavPcmData? {
        if (bytes.size < 44) return null
        if (!matchesAscii(bytes, 0, "RIFF") || !matchesAscii(bytes, 8, "WAVE")) return null

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val riffChunkSizeLong = buffer.getInt(4).toLong() and 0xFFFF_FFFFL
        if (riffChunkSizeLong < 4L) return null
        if (riffChunkSizeLong != 0xFFFF_FFFFL && riffChunkSizeLong + 8L > bytes.size.toLong()) {
            return null
        }

        var offset = 12
        var fmtSeen = false
        var audioFormat = -1
        var channelCount = -1
        var sampleRate = -1
        var byteRate = -1L
        var blockAlign = -1
        var bitsPerSample = -1
        var dataOffset = -1
        var dataSize = -1

        val effectiveEnd = if (riffChunkSizeLong != 0xFFFF_FFFFL) {
            minOf(bytes.size.toLong(), riffChunkSizeLong + 8L).toInt()
        } else {
            bytes.size
        }

        while (offset + 8 <= effectiveEnd) {
            val chunkSizeLong = buffer.getInt(offset + 4).toLong() and 0xFFFF_FFFFL
            if (chunkSizeLong > Int.MAX_VALUE.toLong()) return null
            val chunkDataStart = offset + 8
            if (chunkDataStart.toLong() + chunkSizeLong > effectiveEnd.toLong()) return null
            val chunkSize = chunkSizeLong.toInt()

            when {
                matchesAscii(bytes, offset, "fmt ") -> {
                    if (fmtSeen || chunkSize < 16) return null
                    fmtSeen = true
                    audioFormat = buffer.getShort(chunkDataStart).toInt() and 0xFFFF
                    channelCount = buffer.getShort(chunkDataStart + 2).toInt() and 0xFFFF
                    sampleRate = buffer.getInt(chunkDataStart + 4)
                    byteRate = buffer.getInt(chunkDataStart + 8).toLong() and 0xFFFF_FFFFL
                    blockAlign = buffer.getShort(chunkDataStart + 12).toInt() and 0xFFFF
                    bitsPerSample = buffer.getShort(chunkDataStart + 14).toInt() and 0xFFFF
                }
                matchesAscii(bytes, offset, "data") && dataOffset < 0 -> {
                    dataOffset = chunkDataStart
                    dataSize = chunkSize
                }
            }

            // WAV chunks are padded to even byte boundaries
            val paddedSize = chunkSizeLong + (chunkSizeLong and 1L)
            val nextOffset = chunkDataStart.toLong() + paddedSize
            if (nextOffset <= offset.toLong() || nextOffset > effectiveEnd.toLong()) break
            offset = nextOffset.toInt()
        }

        if (!fmtSeen) return null
        if (audioFormat != 1) return null // PCM only
        if (channelCount !in 1..2) return null
        if (bitsPerSample != 16) return null
        if (sampleRate !in 8_000..192_000) return null

        val expectedBlockAlign = channelCount * (bitsPerSample / 8)
        if (blockAlign != expectedBlockAlign) return null

        val expectedByteRate = sampleRate.toLong() * expectedBlockAlign.toLong()
        if (byteRate != expectedByteRate) return null

        if (dataOffset < 0 || dataSize <= 0) return null
        if (dataSize % expectedBlockAlign != 0) return null
        if (dataOffset.toLong() + dataSize.toLong() > effectiveEnd.toLong()) return null

        val pcm = bytes.copyOfRange(dataOffset, dataOffset + dataSize)
        return WavPcmData(
            sampleRate = sampleRate,
            channelCount = channelCount,
            bitsPerSample = bitsPerSample,
            pcmBytes = pcm
        )
    }

    private fun matchesAscii(bytes: ByteArray, offset: Int, tag: String): Boolean {
        if (offset < 0 || offset + tag.length > bytes.size) return false
        for (i in tag.indices) {
            if (bytes[offset + i].toInt() != tag[i].code) return false
        }
        return true
    }
}
