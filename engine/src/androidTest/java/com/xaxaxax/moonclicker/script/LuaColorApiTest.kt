package com.xaxaxax.moonclicker.script

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 找色請求與 `vision.pixel` 的參數檢查（Tier 0）。請求先解析才檢查影格來源，所以沒有影格也驗得到。
 * 實際找色見 `VisionColorTest`。
 */
@RunWith(AndroidJUnit4::class)
class LuaColorApiTest {

    @Test
    fun malformed_colors_requests_fail_with_a_message_that_names_the_problem() = LuaScriptRunner().use { runner ->
        val outcome = runner.run(
            """
            local function err(f, ...) local ok, e = pcall(f, ...); return tostring(e) end
            local ok = { {0, 0, 0xFF0000} }
            data.set("empty", err(vision.find, { colors = {} }))
            data.set("not_table", err(vision.find, { colors = 0xFF0000 }))
            data.set("point", err(vision.find, { colors = { 0xFF0000 } }))
            data.set("short", err(vision.find, { colors = { {0, 0} } }))
            data.set("fraction", err(vision.find, { colors = { {0, 0.5, 0xFF0000} } }))
            data.set("range", err(vision.find, { colors = { {0, 0, 0x1000000} } }))
            data.set("both", err(vision.find, { colors = ok, text = "OK" }))
            data.set("threshold", err(vision.find, { colors = ok, threshold = 0.9 }))
            data.set("top_max_diff", err(vision.find, { colors = ok, max_diff = 8 }))
            data.set("max_diff_range", err(vision.find, { colors = { {0, 0, 0xFF0000}, max_diff = 256 } }))
            data.set("max_diff_image", err(vision.find, { image = { path = "a.png", max_diff = 8 } }))
            data.set("colors_gray", err(vision.wait, { colors = { {0, 0, 0xFF0000}, gray = true } }))
            data.set("valid", err(vision.find, { colors = { {0, 0, 0xFF0000}, {4, -2, 0x00FF00}, max_diff = 0 } }))
            data.set("valid_absolute", err(vision.find, { colors = { {612, 48, 0xFF0000}, {600, 56, 0x00FF00} } }))
            data.set("pixel_negative", err(vision.pixel, -1, 0))
            data.set("pixel_far", err(vision.pixel, 0, 100000))
            data.set("pixel_missing", err(vision.pixel, 0))
            """.trimIndent(),
        )

        assertEquals(EngineRunState.Finished, outcome.runState)
        fun assertMentions(key: String, fragment: String) {
            val message = outcome.data[key] as String
            assertTrue("$key: expected a message mentioning '$fragment', got: $message", fragment in message)
        }
        assertMentions("empty", "at least one {dx, dy, color} point")
        assertMentions("not_table", "`colors` must be a table")
        assertMentions("point", "`colors[1]` must be a {dx, dy, color} table")
        assertMentions("short", "three integers")
        assertMentions("fraction", "three integers")
        assertMentions("range", "0xRRGGBB")
        assertMentions("both", "exactly one of `image`")
        assertMentions("threshold", "`threshold` belongs inside the request kind")
        assertMentions("top_max_diff", "`max_diff` belongs inside the request kind")
        assertMentions("max_diff_range", "colors.max_diff must be an integer from 0 to 255")
        assertMentions("max_diff_image", "image has no option `max_diff`")
        assertMentions("colors_gray", "colors has no option `gray`")
        // 請求解析通過，才走到影格來源的檢查。
        assertMentions("valid", "vision is unavailable")
        assertMentions("valid_absolute", "vision is unavailable")
        assertMentions("pixel_negative", "outside the screen")
        assertMentions("pixel_far", "outside the screen")
        assertMentions("pixel_missing", "number expected")
    }
}
