package dev.connpositor.client

import dev.connpositor.protocol.VideoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NalUnitsTest {
    private fun nal(vararg bytes: Int) = bytes.map { it.toByte() }.toByteArray()

    @Test
    fun extractsHevcParameterSets() {
        val vps = nal(0, 0, 0, 1, 0x40, 0x01, 0xAA)
        val sps = nal(0, 0, 0, 1, 0x42, 0x01, 0xBB)
        val pps = nal(0, 0, 1, 0x44, 0x01, 0xCC) // 3-byte start code
        val idr = nal(0, 0, 0, 1, 0x26, 0x01, 0xDD, 0xEE)
        val au = vps + sps + pps + idr
        assertArrayEquals(vps + sps + pps, NalUnits.parameterSets(au, VideoCodec.HEVC))
    }

    @Test
    fun extractsH264ParameterSets() {
        val sps = nal(0, 0, 0, 1, 0x67, 0x64, 0x00)
        val pps = nal(0, 0, 0, 1, 0x68, 0xEE)
        val idr = nal(0, 0, 0, 1, 0x65, 0x88, 0x84)
        assertArrayEquals(sps + pps, NalUnits.parameterSets(sps + pps + idr, VideoCodec.H264))
    }

    @Test
    fun noParameterSetsInPFrame() {
        val p = nal(0, 0, 0, 1, 0x02, 0x01, 0xD0)
        assertNull(NalUnits.parameterSets(p, VideoCodec.HEVC))
    }
}
