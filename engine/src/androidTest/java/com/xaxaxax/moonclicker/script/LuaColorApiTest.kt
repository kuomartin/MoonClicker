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
            data.set("base", err(vision.find, { colors = { {1, 0, 0xFF0000} } }))
            data.set("both", err(vision.find, { colors = ok, text = "OK" }))
            data.set("threshold", err(vision.find, { colors = ok, threshold = 0.9 }))
            data.set("tolerance_range", err(vision.find, { colors = ok, tolerance = 256 }))
            data.set("tolerance_image", err(vision.find, { image = "a.png", tolerance = 8 }))
            data.set("scale", err(vision.find, { colors = ok, scale = 0.5 }))
            data.set("gray", err(vision.wait, { colors = ok, gray = true }))
            data.set("exact", err(vision.find_any, { { colors = ok, exact = true } }))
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
        assertMentions("base", "base point")
        assertMentions("both", "exactly one of `image`")
        assertMentions("threshold", "use `tolerance`")
        assertMentions("tolerance_range", "from 0 to 255")
        assertMentions("tolerance_image", "`tolerance` only applies to colors requests")
        assertMentions("scale", "`scale` only applies to image requests")
        assertMentions("gray", "`gray` only applies to image requests")
        assertMentions("exact", "`exact` only applies to text requests")
        assertMentions("pixel_negative", "outside the screen")
        assertMentions("pixel_far", "outside the screen")
        assertMentions("pixel_missing", "number expected")
    }
}
