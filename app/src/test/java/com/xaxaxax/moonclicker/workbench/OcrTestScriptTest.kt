package com.xaxaxax.moonclicker.workbench

import org.junit.Assert.assertEquals
import org.junit.Test

/** `/ocr-test` 的相似度門檻換算成 `text.max_errors`：與舊的「1 − 錯字數 / 目標長度 ≥ 門檻」等價。 */
class OcrTestScriptTest {

    @Test
    fun `threshold maps to the largest error count whose similarity still passes`() {
        // 1 − 1/5 = 0.8 剛好達標；浮點數的 (1 − 0.8) × 5 是 0.999…，不能因此少算一個。
        assertEquals(1, OcrTestScript.maxErrorsFor("START", 0.8))
        assertEquals(0, OcrTestScript.maxErrorsFor("START", 0.81))
        assertEquals(2, OcrTestScript.maxErrorsFor("合作紀念禮包領取", 0.75))
        assertEquals(0, OcrTestScript.maxErrorsFor("OK", 0.8))
    }

    @Test
    fun `whitespace does not count toward the target length`() {
        assertEquals(1, OcrTestScript.maxErrorsFor("S T A R T", 0.8))
        assertEquals(1, OcrTestScript.maxErrorsFor("開始　遊戲\n", 0.75))
    }

    @Test
    fun `thresholds outside zero to one are clamped`() {
        assertEquals(0, OcrTestScript.maxErrorsFor("START", 1.5))
        assertEquals(5, OcrTestScript.maxErrorsFor("START", -1.0))
    }
}
