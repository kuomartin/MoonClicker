package com.xaxaxax.moonclicker.script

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

/** 彩色模板對真實影格的比對。其他 vision 測試的模板都是黑白的，測不出色彩通道的順序。 */
@RunWith(AndroidJUnit4::class)
class TemplateColorTest {

    @get:Rule
    val env = Tier1Env()

    /**
     * 帶 alpha 的 PNG 由 `imread` 讀出是 BGRA，影格是 RGBA；沒轉的話紅藍對調，這組紅、綠、藍色塊在
     * 自己的位置上分數只剩約 0.56。
     */
    @Test
    fun a_colored_template_with_alpha_matches_its_own_colors() {
        val displayId = env.stage()
        PuppetActivity.setSwatches(true)
        env.awaitSettled(displayId)
        val swatch = PuppetRecorder.current.swatchRects.first()
        val roi = "{ ${swatch.left - MARGIN}, ${swatch.top - MARGIN}, ${swatch.width() + 2 * MARGIN}, ${swatch.height() + 2 * MARGIN} }"

        val outcome = LuaScriptRunner(service = env.service, displayId = displayId, hasVision = true).use {
            it.run(
                main = """
                    local hit = vision.find({ image = "swatch.png", roi = $roi, threshold = 0 })
                    data.set("confidence", hit and hit.confidence or -1)
                """.trimIndent(),
                assets = mapOf("swatch.png" to PuppetSwatch.png()),
            )
        }

        assertEquals(EngineRunState.Finished, outcome.runState)
        val confidence = outcome.data["confidence"] as Double
        assertTrue("confidence $confidence", confidence >= 0.99)
    }

    private companion object {
        const val MARGIN = 20
    }
}
