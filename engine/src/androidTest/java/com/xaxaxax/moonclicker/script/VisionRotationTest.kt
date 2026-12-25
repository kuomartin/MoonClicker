package com.xaxaxax.moonclicker.script

import android.content.pm.ActivityInfo
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.script.puppet.PuppetActivity
import com.xaxaxax.moonclicker.script.puppet.PuppetMarker
import com.xaxaxax.moonclicker.script.puppet.PuppetRecorder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * 腳本執行中 VD 旋轉：`screen` 與 `vision.*` 換到新的影格尺寸（ADR-0017 的 Consequences）。
 *
 * [VisionCoordinatesTest] 驗的是啟動前就轉好的情況；這裡驗啟動之後才轉。轉向後沿用啟動時的 reader
 * 的話，影格被拉伸成舊的長寬，`screen` 回報舊尺寸，marker 也比不中或比在錯的位置。
 */
@RunWith(Parameterized::class)
class VisionRotationTest(private val turn: Turn) {

    /** 從 [from] 起跑，腳本執行中轉到 [to]。 */
    enum class Turn(val from: Orientation, val to: Int, val toSize: Pair<Int, Int>) {
        PORTRAIT_TO_LANDSCAPE(
            Orientation.PORTRAIT,
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            Tier1Env.HEIGHT to Tier1Env.WIDTH,
        ),
        LANDSCAPE_TO_PORTRAIT(
            Orientation.LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            Tier1Env.WIDTH to Tier1Env.HEIGHT,
        ),
    }

    @get:Rule
    val env = Tier1Env()

    @Test
    fun screen_follows_the_rotation() {
        val displayId = env.stage(turn.from)
        val before = PuppetRecorder.current.contentSize!!

        LuaScriptRunner(env.service, displayId, hasVision = true).use { runner ->
            runner.start(
                """
                data.set("before", { w = screen.width, h = screen.height, r = screen.rotation })
                local deadline = 20000
                while screen.width == ${before.first} and deadline > 0 do
                    sleep(50)
                    deadline = deadline - 50
                end
                data.set("after", { w = screen.width, h = screen.height, r = screen.rotation })
                """.trimIndent(),
            )
            runner.awaitData("before")
            rotate(displayId)

            val outcome = runner.await(30_000)
            assertEquals(outcome.error, EngineRunState.Finished, outcome.runState)
            assertEquals("screen before the rotation", before, size(outcome.data["before"]))
            assertEquals(
                "screen.width/height never followed the rotation to ${turn.toSize}",
                turn.toSize,
                size(outcome.data["after"]),
            )
            assertEquals(
                "screen.rotation after the rotation",
                env.displayRotation(displayId),
                JSONObject(outcome.data["after"] as String).getInt("r"),
            )
        }
    }

    /**
     * `vision.wait` 等到一半 VD 轉向，轉完才出現的 marker 仍比得中、座標落在 puppet 畫的位置。
     *
     * marker 在轉向前藏起來、轉場結束後才畫：轉場中的影格裡 marker 會在過渡位置（見
     * [Tier1Env.awaitSettled]），那時比中的座標不代表任何東西。
     */
    @Test
    fun a_wait_spanning_the_rotation_finds_the_marker_where_it_was_drawn() {
        val displayId = env.stage(turn.from)
        PuppetActivity.setVisible(marker = false, glyph = true)
        env.awaitSettled(displayId)

        LuaScriptRunner(env.service, displayId, hasVision = true).use { runner ->
            runner.start(
                """
                data.set("waiting", true)
                local hit = vision.wait("marker.png", 30000)
                data.set("found", hit ~= nil)
                if hit ~= nil then
                    data.set("cx", hit.cx)
                    data.set("cy", hit.cy)
                end
                data.set("screen", { w = screen.width, h = screen.height })
                """.trimIndent(),
                assets = mapOf("marker.png" to PuppetMarker.png()),
            )
            runner.awaitData("waiting")
            // 讓 wait 先以舊的 reader 跑幾輪。
            Thread.sleep(500)
            rotate(displayId)
            env.awaitSettled(displayId)
            PuppetActivity.setVisible(marker = true, glyph = true)

            val outcome = runner.await(40_000)
            assertEquals(outcome.error, EngineRunState.Finished, outcome.runState)
            if (outcome.data["found"] != true) env.assumeFramesHaveContent(displayId)
            val marker = PuppetRecorder.current.markerRect!!
            assertEquals(
                "vision.wait never matched the marker after the display turned to ${turn.toSize}\n" +
                        "last match = ${outcome.lastVisionResult}\n" +
                        env.logcat("VisionMatcher", "NativeImageReader", "GlesDistributor", "LuaEngine"),
                true,
                outcome.data["found"],
            )
            val cx = (outcome.data["cx"] as Double).toInt()
            val cy = (outcome.data["cy"] as Double).toInt()
            assertTrue(
                "after turning to ${turn.toSize} vision put the marker at ($cx, $cy) but it was drawn at $marker",
                marker.contains(cx, cy),
            )
            assertEquals(turn.toSize, size(outcome.data["screen"]))
        }
    }

    /** 要求 [Turn.to]，等到 puppet 的 content 換成 [Turn.toSize]；轉不動時同 [Tier1Env.rotate] 以 assume 略過。 */
    private fun rotate(displayId: Int) {
        PuppetActivity.requestOrientation(turn.to)
        assumeTrue(
            "the puppet asked for ${turn.toSize} but display $displayId never followed — content is " +
                    "still ${PuppetRecorder.current.contentSize}",
            PuppetRecorder.await(10_000) { it.contentSize == turn.toSize } != null,
        )
    }

    /** `data.set` 的 table 以 JSON 字串過橋。 */
    private fun size(value: Any?): Pair<Int, Int> {
        val table = JSONObject(value as String)
        return table.getInt("w") to table.getInt("h")
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun turns() = Turn.entries
    }
}
