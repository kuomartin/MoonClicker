package com.xaxaxax.moonclicker.script

import android.hardware.display.DisplayManager
import com.xaxaxax.moonclicker.engine.streaming.H264EncoderSink
import com.xaxaxax.moonclicker.engine.streaming.displayFrameSizes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test

/**
 * VD 在串流中途旋轉時，`/mirror/h264` 的串流在同一條連線上換成新解析度：新的 SPS 宣告新尺寸，
 * 後面接著關鍵影格（ADR-0017 的 Consequences）。解碼端只靠 SPS 換解析度，所以斷言的是 SPS 本身。
 */
class H264RotationTest {

    @get:Rule
    val env = Tier1Env()

    @Test
    fun the_stream_switches_to_the_rotated_size_with_a_new_sps_and_a_key_frame() {
        val displayId = env.stage(Orientation.PORTRAIT)
        val displayManager = env.context.getSystemService(DisplayManager::class.java)
        val sizes = MutableStateFlow<List<Pair<Int, Int>>>(emptyList())
        val frameSizes = displayFrameSizes(displayManager, env.service, displayId)
            .onEach { size -> sizes.update { it + size } }
        val sink = H264EncoderSink(env.service, displayId, frameSizes)

        // 依序收到的 SPS 解析度；每一項之後有沒有出現過 IDR。
        val parameterSets = MutableStateFlow<List<Pair<Pair<Int, Int>, Boolean>>>(emptyList())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            scope.launch {
                sink.h264Flow.collect { buffer ->
                    for (nal in nalUnits(buffer)) {
                        when (nal[0].toInt() and 0x1f) {
                            NAL_SPS -> {
                                val size = spsResolution(nal)
                                parameterSets.update { if (it.lastOrNull()?.first == size) it else it + (size to false) }
                            }
                            NAL_IDR -> parameterSets.update { sets ->
                                if (sets.isEmpty()) sets else sets.dropLast(1) + (sets.last().first to true)
                            }
                        }
                    }
                }
            }

            val portrait = Tier1Env.WIDTH to Tier1Env.HEIGHT
            val landscape = Tier1Env.HEIGHT to Tier1Env.WIDTH
            assertNotNull(
                "the stream never announced $portrait followed by a key frame: ${parameterSets.value}",
                await(parameterSets) { sets -> sets.any { it == (portrait to true) } },
            )

            env.rotate(displayId, Orientation.LANDSCAPE)

            assertNotNull(
                "after the display turned the stream never announced $landscape followed by a key frame: " +
                        "${parameterSets.value}; frame sizes seen ${sizes.value}",
                await(parameterSets) { sets -> sets.lastOrNull() == (landscape to true) },
            )
            assertEquals(portrait, parameterSets.value.first().first)
        } finally {
            scope.cancel()
        }
    }

    private fun <T> await(flow: MutableStateFlow<T>, condition: (T) -> Boolean): T? = runBlocking {
        withTimeoutOrNull(15_000) { flow.first(condition) }
    }

    private companion object {
        const val NAL_IDR = 5
        const val NAL_SPS = 7

        /** Annex B 位元組流裡的 NAL unit（不含 start code）。 */
        fun nalUnits(stream: ByteArray): List<ByteArray> {
            val starts = mutableListOf<Int>()
            var i = 0
            while (i + 2 < stream.size) {
                if (stream[i].toInt() == 0 && stream[i + 1].toInt() == 0 && stream[i + 2].toInt() == 1) {
                    starts += i + 3
                    i += 3
                } else {
                    i++
                }
            }
            return starts.mapIndexed { index, start ->
                var end = if (index + 1 < starts.size) starts[index + 1] - 3 else stream.size
                // 4 位元組的 start code 多出來的那個 0 屬於下一個 start code。
                while (end > start && stream[end - 1].toInt() == 0) end--
                stream.copyOfRange(start, end)
            }.filter { it.isNotEmpty() }
        }

        /** SPS（含 NAL header）宣告的顯示解析度，已扣掉 frame cropping。 */
        fun spsResolution(nal: ByteArray): Pair<Int, Int> {
            val bits = BitReader(withoutEmulationPrevention(nal, from = 1))
            val profile = bits.u(8)
            bits.u(16) // constraint flags、level_idc
            bits.ue() // seq_parameter_set_id
            var chromaFormat = 1
            if (profile in HIGH_PROFILES) {
                chromaFormat = bits.ue()
                if (chromaFormat == 3) bits.u(1)
                bits.ue() // bit_depth_luma_minus8
                bits.ue() // bit_depth_chroma_minus8
                bits.u(1) // qpprime_y_zero_transform_bypass_flag
                if (bits.u(1) == 1) {
                    repeat(if (chromaFormat == 3) 12 else 8) { list ->
                        if (bits.u(1) == 1) skipScalingList(bits, if (list < 6) 16 else 64)
                    }
                }
            }
            bits.ue() // log2_max_frame_num_minus4
            when (bits.ue()) { // pic_order_cnt_type
                0 -> bits.ue()
                1 -> {
                    bits.u(1)
                    bits.se()
                    bits.se()
                    repeat(bits.ue()) { bits.se() }
                }
            }
            bits.ue() // max_num_ref_frames
            bits.u(1) // gaps_in_frame_num_value_allowed_flag
            val widthInMbs = bits.ue() + 1
            val heightInMapUnits = bits.ue() + 1
            val frameMbsOnly = bits.u(1)
            if (frameMbsOnly == 0) bits.u(1)
            bits.u(1) // direct_8x8_inference_flag
            var crop = IntArray(4)
            if (bits.u(1) == 1) crop = IntArray(4) { bits.ue() }
            val cropUnitX = if (chromaFormat == 0 || chromaFormat == 3) 1 else 2
            val cropUnitY = (2 - frameMbsOnly) * (if (chromaFormat == 1) 2 else 1)
            val width = widthInMbs * 16 - (crop[0] + crop[1]) * cropUnitX
            val height = (2 - frameMbsOnly) * heightInMapUnits * 16 - (crop[2] + crop[3]) * cropUnitY
            return width to height
        }

        val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

        fun skipScalingList(bits: BitReader, size: Int) {
            var last = 8
            var next = 8
            repeat(size) {
                if (next != 0) next = (last + bits.se() + 256) % 256
                if (next != 0) last = next
            }
        }

        fun withoutEmulationPrevention(nal: ByteArray, from: Int): ByteArray {
            val out = ArrayList<Byte>(nal.size)
            var zeros = 0
            for (i in from until nal.size) {
                val b = nal[i]
                if (zeros >= 2 && b.toInt() == 3) {
                    zeros = 0
                    continue
                }
                zeros = if (b.toInt() == 0) zeros + 1 else 0
                out += b
            }
            return out.toByteArray()
        }
    }

    private class BitReader(private val data: ByteArray) {
        private var position = 0

        fun u(count: Int): Int {
            var value = 0
            repeat(count) {
                val byte = data[position / 8].toInt() and 0xff
                value = (value shl 1) or ((byte shr (7 - position % 8)) and 1)
                position++
            }
            return value
        }

        fun ue(): Int {
            var leadingZeros = 0
            while (u(1) == 0) leadingZeros++
            return (1 shl leadingZeros) - 1 + u(leadingZeros)
        }

        fun se(): Int {
            val code = ue()
            return if (code % 2 == 1) (code + 1) / 2 else -(code / 2)
        }
    }
}
