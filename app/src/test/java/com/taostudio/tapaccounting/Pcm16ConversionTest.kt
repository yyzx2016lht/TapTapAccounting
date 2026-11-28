package com.taostudio.tapaccounting

import org.junit.Assert.assertEquals
import org.junit.Test

class Pcm16ConversionTest {

    @Test
    fun `zero length writes nothing`() {
        val out = FloatArray(4)
        assertEquals(0, pcm16LeToFloatArray(ByteArray(0), 0, out))
    }

    @Test
    fun `odd trailing byte is ignored`() {
        val bytes = byteArrayOf(0x00, 0x40, 0x7F)
        val out = FloatArray(4)
        assertEquals(1, pcm16LeToFloatArray(bytes, bytes.size, out))
        assertEquals(0.5f, out[0], 0f)
        assertEquals(0f, out[1], 0f)
    }

    @Test
    fun `positive full scale maps to just under one`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0x7F)
        val out = FloatArray(1)
        assertEquals(1, pcm16LeToFloatArray(bytes, bytes.size, out))
        assertEquals(32767f / 32768f, out[0], 0f)
    }

    @Test
    fun `negative full scale maps to minus one`() {
        val bytes = byteArrayOf(0x00, 0x80.toByte())
        val out = FloatArray(1)
        assertEquals(1, pcm16LeToFloatArray(bytes, bytes.size, out))
        assertEquals(-1f, out[0], 0f)
    }

    @Test
    fun `silence maps to zero`() {
        val bytes = byteArrayOf(0x00, 0x00)
        val out = FloatArray(1)
        pcm16LeToFloatArray(bytes, bytes.size, out)
        assertEquals(0f, out[0], 0f)
    }

    @Test
    fun `little endian halves are assembled correctly`() {
        // 0x1234 = 4660 → 4660 / 32768
        val bytes = byteArrayOf(0x34, 0x12)
        val out = FloatArray(1)
        pcm16LeToFloatArray(bytes, bytes.size, out)
        assertEquals(4660f / 32768f, out[0], 0f)
    }

    @Test
    fun `only the declared prefix is converted`() {
        val bytes = byteArrayOf(0x00, 0x40, 0x00, 0x40)
        val out = FloatArray(4)
        assertEquals(1, pcm16LeToFloatArray(bytes, 2, out))
        assertEquals(0.5f, out[0], 0f)
        assertEquals(0f, out[1], 0f)
    }

    @Test
    fun `length beyond buffer is clamped`() {
        val bytes = byteArrayOf(0x00, 0x40)
        val out = FloatArray(2)
        assertEquals(1, pcm16LeToFloatArray(bytes, 999, out))
    }

    @Test
    fun `output array smaller than input is respected`() {
        val bytes = ByteArray(8) { 0x00 }
        val out = FloatArray(2)
        assertEquals(2, pcm16LeToFloatArray(bytes, bytes.size, out))
    }

    @Test
    fun `negative length converts nothing`() {
        val bytes = byteArrayOf(0x00, 0x40)
        val out = FloatArray(2)
        assertEquals(0, pcm16LeToFloatArray(bytes, -3, out))
    }

    @Test
    fun `sample cap is positive and aligned`() {
        assertEquals(ASR_SAMPLE_RATE * 60 * 10, MAX_ASR_SAMPLES)
    }
}
