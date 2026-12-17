package com.xaxaxax.moonclicker.script

import android.graphics.Rect
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.script.puppet.PuppetActivity
import com.xaxaxax.moonclicker.script.puppet.PuppetRecorder
import com.xaxaxax.moonclicker.script.puppet.PuppetSwatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * 找色請求與 `vision.pixel` 對真實影格的行為。puppet 畫兩組 [PuppetSwatch]，位置來自
 * [PuppetRecorder]，與 vision 的結果互相獨立。
 */
@RunWith(AndroidJUnit4::class)
class VisionColorTest {

    @get:Rule
    val env = Tier1Env()

    /** 影格經過 GLES distributor；色彩要原樣送到，找色的 tolerance 才有意義。 */
    @Test
    fun pixel_reads_the_colors_the_puppet_drew() {
        val (displayId, swatch) = stageWithSwatches()

        val outcome = env.runScript(
            displayId,
            """
            data.set("base", vision.pixel(${swatch.left + CENTER}, ${swatch.top + CENTER}))
            data.set("right", vision.pixel(${swatch.left + PuppetSwatch.CELL + CENTER}, ${swatch.top + CENTER}))
            data.set("below", vision.pixel(${swatch.left + CENTER}, ${swatch.top + PuppetSwatch.CELL + CENTER}))
            """.trimIndent(),
        )

        assertEquals(EngineRunState.Finished, outcome.runState)
        listOf("base", "right", "below").forEachIndexed { i, key ->
            val read = (outcome.data[key] as Number).toInt()
            assertTrue(
                "$key: read 0x%06X, drawn 0x%06X".format(read, PuppetSwatch.COLORS[i]),
                maxChannelDiff(read, PuppetSwatch.COLORS[i]) <= PIPELINE_TOLERANCE,
            )
        }
    }

    @Test
    fun find_puts_the_hit_box_on_the_drawn_pattern() {
        val (displayId, swatch) = stageWithSwatches()

        val outcome = env.runScript(
            displayId,
            """
            local hit = vision.find({ colors = ${patternLua()}, roi = ${roiAround(swatch)} })
            data.set("found", hit ~= nil)
            if hit then
                data.set("x", hit.x); data.set("y", hit.y); data.set("w", hit.w); data.set("h", hit.h)
                data.set("confidence", hit.confidence)
            end
            """.trimIndent(),
        )

        assertEquals(EngineRunState.Finished, outcome.runState)
        assertEquals("no hit; last match = ${outcome.lastVisionResult}", true, outcome.data["found"])
        val x = (outcome.data["x"] as Number).toInt()
        val y = (outcome.data["y"] as Number).toInt()
        assertTrue("hit at ($x, $y), swatch drawn at $swatch", abs(x - swatch.left) <= 1 && abs(y - swatch.top) <= 1)
        assertEquals(PuppetSwatch.CELL + 1, (outcome.data["w"] as Number).toInt())
        assertEquals(PuppetSwatch.CELL + 1, (outcome.data["h"] as Number).toInt())
    }

    /** 以實際讀到的顏色為基準偏移，邊界只取決於 tolerance 的比較，不受色彩管線的誤差影響。 */
    @Test
    fun a_channel_off_by_the_tolerance_matches_and_one_more_does_not() {
        val (displayId, swatch) = stageWithSwatches()

        val outcome = env.runScript(
            displayId,
            """
            local base = vision.pixel(${swatch.left}, ${swatch.top})
            local function request(offset)
                return { colors = { {0, 0, base + offset * 0x100} }, tolerance = 16, roi = ${roiAround(swatch)} }
            end
            data.set("within", vision.find(request(16)) ~= nil)
            data.set("beyond", vision.find(request(17)) ~= nil)
            """.trimIndent(),
        )

        assertEquals(EngineRunState.Finished, outcome.runState)
        assertEquals(true, outcome.data["within"])
        assertEquals(false, outcome.data["beyond"])
    }

    @Test
    fun a_roi_that_leaves_out_one_point_does_not_match() {
        val (displayId, swatch) = stageWithSwatches()
        // 只框住上排兩塊，下面那塊在 roi 外。
        val topRow = Rect(swatch.left - MARGIN, swatch.top - MARGIN, swatch.right + MARGIN, swatch.top + PuppetSwatch.CELL)

        val outcome = env.runScript(
            displayId,
            """
            data.set("partial", vision.find({ colors = ${patternLua()}, roi = ${roiLua(topRow)} }) ~= nil)
            data.set("whole", vision.find({ colors = ${patternLua()}, roi = ${roiAround(swatch)} }) ~= nil)
            """.trimIndent(),
        )

        assertEquals(EngineRunState.Finished, outcome.runState)
        assertEquals(false, outcome.data["partial"])
        assertEquals(true, outcome.data["whole"])
    }

    /** 實心色塊裡每個位置都一樣像；去重沒做好的話，同一組圖樣會回傳好幾次。 */
    @Test
    fun find_all_returns_each_drawn_pattern_once() {
        val (displayId, _) = stageWithSwatches()
        val drawn = PuppetRecorder.current.swatchRects

        val outcome = env.runScript(
            displayId,
            """
            local hits = vision.find_all({ colors = ${patternLua()} })
            data.set("count", #hits)
            for i, hit in ipairs(hits) do
                data.set("x" .. i, hit.x); data.set("y" .. i, hit.y)
            end
            """.trimIndent(),
        )

        assertEquals(EngineRunState.Finished, outcome.runState)
        assertEquals("hits: ${outcome.data}", drawn.size, (outcome.data["count"] as Number).toInt())
        drawn.forEachIndexed { i, rect ->
            val x = (outcome.data["x${i + 1}"] as Number).toInt()
            val y = (outcome.data["y${i + 1}"] as Number).toInt()
            assertTrue("hit ${i + 1} at ($x, $y), drawn at $rect", abs(x - rect.left) <= 1 && abs(y - rect.top) <= 1)
        }
    }

    @Test
    fun wait_blocks_until_the_pattern_appears() {
        val (displayId, swatch) = stageWithSwatches()
        PuppetActivity.setSwatches(false)
        env.awaitSettled(displayId)
        PuppetActivity.setSwatches(true, APPEAR_DELAY_MS)

        val started = SystemClock.uptimeMillis()
        val outcome = env.runScript(
            displayId,
            """
            data.set("found", vision.wait({ colors = ${patternLua()}, roi = ${roiAround(swatch)} }, 15000) ~= nil)
            """.trimIndent(),
        )
        val elapsed = SystemClock.uptimeMillis() - started

        assertEquals(EngineRunState.Finished, outcome.runState)
        assertEquals(true, outcome.data["found"])
        assertTrue("matched after ${elapsed}ms, before the pattern was drawn", elapsed >= APPEAR_DELAY_MS)
    }

    /** wait_until 期間影格固定，vision.pixel 改讀固定的那一張。 */
    @Test
    fun pixel_inside_wait_until_reads_the_pinned_frame() {
        val (displayId, swatch) = stageWithSwatches()

        val outcome = env.runScript(
            displayId,
            """
            data.set("pixel", vision.wait_until(function()
                return vision.pixel(${swatch.left}, ${swatch.top})
            end))
            """.trimIndent(),
        )

        assertEquals(EngineRunState.Finished, outcome.runState)
        val read = (outcome.data["pixel"] as Number).toInt()
        assertTrue(
            "read 0x%06X".format(read),
            maxChannelDiff(read, PuppetSwatch.COLORS[0]) <= PIPELINE_TOLERANCE,
        )
    }

    /**
     * 彩色模板要以 RGBA 比對：帶 alpha 的 PNG 由 `imread` 讀出是 BGRA，沒轉的話紅藍對調，
     * 這組紅、綠、藍色塊的分數只剩約 0.56。黑白的標記模板測不出這件事。
     */
    @Test
    fun a_colored_template_with_alpha_matches_its_own_colors() {
        val (displayId, swatch) = stageWithSwatches()

        val outcome = LuaScriptRunner(service = env.service, displayId = displayId, hasVision = true).use {
            it.run(
                main = """
                    local hit = vision.find({ image = "swatch.png", roi = ${roiAround(swatch)}, threshold = 0 })
                    data.set("confidence", hit and hit.confidence or -1)
                """.trimIndent(),
                assets = mapOf("swatch.png" to PuppetSwatch.png()),
            )
        }

        assertEquals(EngineRunState.Finished, outcome.runState)
        val confidence = outcome.data["confidence"] as Double
        assertTrue("confidence $confidence", confidence >= 0.99)
    }

    private fun stageWithSwatches(): Pair<Int, Rect> {
        val displayId = env.stage()
        PuppetActivity.setSwatches(true)
        env.awaitSettled(displayId)
        return displayId to PuppetRecorder.current.swatchRects.first()
    }

    private fun patternLua(): String {
        val (base, right, below) = PuppetSwatch.COLORS.map { "0x%06X".format(it) }
        return "{ {0, 0, $base}, {${PuppetSwatch.CELL}, 0, $right}, {0, ${PuppetSwatch.CELL}, $below} }"
    }

    private fun roiAround(rect: Rect) =
        roiLua(Rect(rect.left - MARGIN, rect.top - MARGIN, rect.right + MARGIN, rect.bottom + MARGIN))

    private fun roiLua(rect: Rect) = "{ ${rect.left}, ${rect.top}, ${rect.width()}, ${rect.height()} }"

    private fun maxChannelDiff(a: Int, b: Int): Int =
        listOf(16, 8, 0).maxOf { shift -> abs(((a shr shift) and 0xFF) - ((b shr shift) and 0xFF)) }

    private companion object {
        const val CENTER = PuppetSwatch.CELL / 2
        const val MARGIN = 20
        /** 色彩管線允許的誤差；超過就代表 distributor 改了顏色，找色的 tolerance 會被吃掉。 */
        const val PIPELINE_TOLERANCE = 2
        const val APPEAR_DELAY_MS = 2_000L
    }
}
