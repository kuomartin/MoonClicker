package com.xaxaxax.moonclicker.script

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * OCR 相關 Lua API 的參數檢查（Tier 0）。請求先解析才檢查影格來源，所以沒有影格也驗得到。
 * 實際辨識見 `OcrVisionTest`。
 */
@RunWith(AndroidJUnit4::class)
class LuaOcrApiTest {

    @Test
    fun malformed_text_and_image_requests_fail_with_a_message_that_names_the_problem() = LuaScriptRunner().use { runner ->
        val outcome = runner.run(
            """
            local function err(f, ...) local ok, e = pcall(f, ...); return tostring(e) end
            data.set("both", err(vision.find, { image = "a.png", text = "OK" }))
            data.set("neither", err(vision.find, { roi = { 0, 0, 10, 10 } }))
            data.set("empty", err(vision.find, { text = "" }))
            data.set("empty_table", err(vision.find, { text = { max_errors = 1 } }))
            data.set("top_threshold", err(vision.find, { image = "a.png", threshold = 0.9 }))
            data.set("top_gray", err(vision.find_all, { image = "a.png", gray = true }))
            data.set("text_scale", err(vision.find, { text = { "OK", scale = 0.5 } }))
            data.set("text_gray", err(vision.wait, { text = { "OK", gray = true } }))
            data.set("image_exact", err(vision.find_any, { { image = { path = "a.png", exact = true } } }))
            data.set("image_path", err(vision.find, { image = { min_score = 0.9 } }))
            data.set("min_score", err(vision.find, { image = { path = "a.png", min_score = 1.5 } }))
            data.set("scale_range", err(vision.find, { image = { path = "a.png", scale = 2 } }))
            data.set("max_errors", err(vision.find, { text = { "OK", max_errors = -1 } }))
            data.set("unknown", err(vision.find, { image = "a.png", rio = { 0, 0, 10, 10 } }))
            data.set("valid_image", err(vision.find, { image = { path = "a.png", min_score = 0.9, gray = true, scale = 0.5 } }))
            data.set("valid_text", err(vision.find, { text = { "OK", max_errors = 0, exact = true } }))
            data.set("read", err(vision.read))
            data.set("wait_until", err(vision.wait_until, { text = "OK" }))
            """.trimIndent(),
        )

        assertEquals(EngineRunState.Finished, outcome.runState)
        fun assertMentions(key: String, fragment: String) {
            val message = outcome.data[key] as String
            assertTrue("$key: expected a message mentioning '$fragment', got: $message", fragment in message)
        }
        assertMentions("both", "exactly one of `image`")
        assertMentions("neither", "exactly one of `image`")
        assertMentions("empty", "must not be empty")
        assertMentions("empty_table", "first entry")
        assertMentions("top_threshold", "`threshold` belongs inside the request kind")
        assertMentions("top_gray", "`gray` belongs inside the request kind")
        assertMentions("text_scale", "text has no option `scale`")
        assertMentions("text_gray", "text has no option `gray`")
        assertMentions("image_exact", "image has no option `exact`")
        assertMentions("image_path", "image.path")
        assertMentions("min_score", "image.min_score must be a number from 0 to 1")
        assertMentions("scale_range", "image.scale")
        assertMentions("max_errors", "text.max_errors must be an integer")
        assertMentions("unknown", "vision request has no option `rio`")
        // 請求解析通過，才走到影格來源的檢查。
        assertMentions("valid_image", "vision is unavailable")
        assertMentions("valid_text", "vision is unavailable")
        assertMentions("read", "roi")
        assertMentions("wait_until", "function expected")
    }
}
