package com.example

import com.example.engine.WavPcmParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavPcmParserTest {

    private fun buildWav(
        audioFormat: Short = 1,
        channels: Short = 1,
        sampleRate: Int = 22_050,
        bitsPerSample: Short = 16,
        byteRateOverride: Int? = null,
        blockAlignOverride: Short? = null,
        pcmData: ByteArray = byteArrayOf(0x01, 0x02, 0x03, 0x04),
        extraChunk: Pair<String, ByteArray>? = null,
        duplicateFmt: Boolean = false,
        trailingDataChunk: ByteArray? = null
    ): ByteArray {
        val body = ByteArrayOutputStream()
        val computedBlockAlign = (channels * (bitsPerSample / 8)).toShort()
        val computedByteRate = sampleRate * computedBlockAlign

        fun writeFmt() {
            val fmtChunkSize = 16
            val fmtBytes = ByteBuffer.allocate(8 + fmtChunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(fmtChunkSize)
                putShort(audioFormat)
                putShort(channels)
                putInt(sampleRate)
                putInt(byteRateOverride ?: computedByteRate)
                putShort(blockAlignOverride ?: computedBlockAlign)
                putShort(bitsPerSample)
            }.array()
            body.write(fmtBytes)
        }

        writeFmt()
        if (duplicateFmt) {
            writeFmt()
        }

        if (extraChunk != null) {
            val (tag, payload) = extraChunk
            val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(tag.toByteArray(Charsets.US_ASCII))
                putInt(payload.size)
            }.array()
            body.write(header)
            body.write(payload)
            if (payload.size % 2 == 1) {
                body.write(0)
            }
        }

        val dataHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmData.size)
        }.array()
        body.write(dataHeader)
        body.write(pcmData)
        if (pcmData.size % 2 == 1) {
            body.write(0)
        }

        if (trailingDataChunk != null) {
            val secondHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(trailingDataChunk.size)
            }.array()
            body.write(secondHeader)
            body.write(trailingDataChunk)
        }

        val bodyBytes = body.toByteArray()
        val riffHeader = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(4 + bodyBytes.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
        }.array()

        return riffHeader + bodyBytes
    }

    @Test
    fun parse_validMono16BitWav_extractsMetadataAndPcmBytes() {
        val sampleRate = 22_050
        val pcm = ByteArray(sampleRate * 2) { (it % 127).toByte() }
        val wav = buildWav(sampleRate = sampleRate, channels = 1, bitsPerSample = 16, pcmData = pcm)

        val parsed = WavPcmParser.parse(wav)
        assertNotNull(parsed)
        assertEquals(sampleRate, parsed!!.sampleRate)
        assertEquals(1, parsed.channelCount)
        assertEquals(16, parsed.bitsPerSample)
        assertEquals(2, parsed.bytesPerFrame)
        assertEquals(sampleRate, parsed.frameCount)
        assertEquals(1000L, parsed.durationMs)
        assertArrayEquals(pcm, parsed.pcmBytes)
    }

    @Test
    fun parse_validStereoWavWithOddExtraChunk_skipsSubchunkCorrectly() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val wav = buildWav(
            channels = 2,
            sampleRate = 44_100,
            bitsPerSample = 16,
            pcmData = pcm,
            extraChunk = "JUNK" to byteArrayOf(0x0A, 0x0B, 0x0C)
        )

        val parsed = WavPcmParser.parse(wav)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.channelCount)
        assertEquals(44_100, parsed.sampleRate)
        assertEquals(2, parsed.frameCount)
        assertArrayEquals(pcm, parsed.pcmBytes)
    }

    @Test
    fun parse_multipleDataChunks_usesFirstValidDataChunk() {
        val firstPcm = byteArrayOf(1, 2, 3, 4)
        val secondPcm = byteArrayOf(9, 9, 9, 9, 9, 9)
        val wav = buildWav(pcmData = firstPcm, trailingDataChunk = secondPcm)

        val parsed = WavPcmParser.parse(wav)
        assertNotNull(parsed)
        assertArrayEquals(firstPcm, parsed!!.pcmBytes)
    }

    @Test
    fun parse_invalidOrMalformedHeaderFields_returnNullSafely() {
        assertNull(WavPcmParser.parse(ByteArray(0)))
        assertNull(WavPcmParser.parse(ByteArray(20)))

        val badHeader = buildWav()
        badHeader[0] = 'X'.code.toByte()
        assertNull(WavPcmParser.parse(badHeader))

        // Non-PCM format (IEEE float = 3)
        assertNull(WavPcmParser.parse(buildWav(audioFormat = 3)))

        // Unsupported bit depth (24-bit)
        assertNull(WavPcmParser.parse(buildWav(bitsPerSample = 24)))

        // Invalid blockAlign
        assertNull(WavPcmParser.parse(buildWav(channels = 1, bitsPerSample = 16, blockAlignOverride = 4)))

        // Invalid byteRate
        assertNull(WavPcmParser.parse(buildWav(sampleRate = 22_050, byteRateOverride = 12_345)))

        // Duplicate fmt chunk
        assertNull(WavPcmParser.parse(buildWav(duplicateFmt = true)))

        // Unaligned data size for stereo 16-bit (frame size = 4 bytes)
        assertNull(WavPcmParser.parse(buildWav(channels = 2, pcmData = byteArrayOf(1, 2, 3, 4, 5, 6))))

        // Truncated data chunk / RIFF size exceeds buffer
        val valid = buildWav(pcmData = ByteArray(100))
        assertNull(WavPcmParser.parse(valid.copyOf(valid.size - 20)))

        // Empty PCM data
        assertNull(WavPcmParser.parse(buildWav(pcmData = ByteArray(0))))
    }
}
