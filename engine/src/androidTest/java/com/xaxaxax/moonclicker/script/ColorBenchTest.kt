package com.xaxaxax.moonclicker.script

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.script.puppet.PuppetActivity
import com.xaxaxax.moonclicker.script.puppet.PuppetRecorder
import com.xaxaxax.moonclicker.script.puppet.PuppetSwatch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/**
 * #239 的效能比較（spike/vision-colors-bench，不進 master）：vision.pixel、colors 請求、模板。
 * 每個情境先暖身 20 次，再量 [N] 次單次耗時（Lua 內以 now_us 計時），取 p50 與 p90。
 */
@RunWith(AndroidJUnit4::class)
class ColorBenchTest {

    @get:Rule
    val env = Tier1Env()

    @Test
    fun bench() {
        val displayId = env.stage()
        PuppetActivity.setSwatches(true)
        env.awaitSettled(displayId)
        val s = PuppetRecorder.current.swatchRects.first()

        val outcome = LuaScriptRunner(service = env.service, displayId = displayId, hasVision = true).use {
            it.run(main = script(s.left, s.top), assets = mapOf("swatch.png" to swatchPng()), timeoutMs = 600_000)
        }
        assertEquals(outcome.runState.toString(), EngineRunState.Finished, outcome.runState)
        outcome.data.toSortedMap().forEach { (k, v) -> Log.i(TAG, "$k = $v") }
    }

    private fun script(sx: Int, sy: Int) = """
        local SX, SY = $sx, $sy
        local W, H = screen.width, screen.height
        local function bench(name, n, f)
            for _ = 1, 20 do f() end
            local t = {}
            for i = 1, n do local s = now_us(); f(); t[i] = now_us() - s end
            table.sort(t)
            data.set(name .. ".p50", t[math.floor(n * 0.5) + 1])
            data.set(name .. ".p90", t[math.floor(n * 0.9) + 1])
        end

        -- 圖樣內的候選點：第一個是基準點（左上紅塊），其餘落在三個色塊裡。
        local CAND = { {0,0}, {20,0}, {0,20}, {10,10}, {30,10}, {10,30}, {5,5}, {25,5}, {5,25}, {15,15} }
        local function points(k)
            local pts = {}
            for i = 1, k do
                local dx, dy = CAND[i][1], CAND[i][2]
                pts[i] = { dx, dy, vision.pixel(SX + dx, SY + dy) }
            end
            return pts
        end
        local function extent(pts)
            local mx, my = 0, 0
            for _, p in ipairs(pts) do mx = math.max(mx, p[1]); my = math.max(my, p[2]) end
            return mx + 1, my + 1
        end
        local function within(c, want, tol)
            return math.abs((c >> 16) - (want >> 16)) <= tol
               and math.abs(((c >> 8) & 0xff) - ((want >> 8) & 0xff)) <= tol
               and math.abs((c & 0xff) - (want & 0xff)) <= tol
        end
        local function check_pixels(pts, ox, oy)
            for _, p in ipairs(pts) do
                if not within(vision.pixel(ox + p[1], oy + p[2]), p[3], 16) then return false end
            end
            return true
        end

        -- A. 固定位置檢查
        for _, k in ipairs({ 1, 3, 5, 10 }) do
            local pts = points(k)
            local w, h = extent(pts)
            assert(check_pixels(pts, SX, SY))
            assert(vision.find({ colors = pts, roi = { SX, SY, w, h } }))
            bench("A.pixel.k" .. k, 200, function() check_pixels(pts, SX, SY) end)
            bench("A.colors.k" .. k, 200, function() vision.find({ colors = pts, roi = { SX, SY, w, h } }) end)
        end

        -- B. 在區域內找圖樣（3 點）。miss 用畫面上沒有的顏色，掃完整個 roi。
        local hit = points(3)
        local miss = { {0, 0, 0x123456}, {20, 0, 0x123456}, {0, 20, 0x123456} }
        local rois = {
            r100 = { SX - 30, SY - 30, 100, 100 },
            r8th = { math.max(0, SX - 160), math.max(0, SY - 160), 360, 320 },
            full = { 0, 0, W, H },
        }
        for name, roi in pairs(rois) do
            assert(vision.find({ colors = hit, roi = roi }), name)
            assert(vision.find({ image = "swatch.png", roi = roi }), name)
            bench("B.colors_hit." .. name, 100, function() vision.find({ colors = hit, roi = roi }) end)
            bench("B.colors_miss." .. name, 100, function() vision.find({ colors = miss, roi = roi }) end)
            bench("B.template." .. name, 50, function() vision.find({ image = "swatch.png", roi = roi }) end)
            bench("B.template_gray." .. name, 50, function() vision.find({ image = "swatch.png", roi = roi, gray = true }) end)
        end

        -- B3. 在 Lua 裡用 vision.pixel 逐點掃 100x100（miss，掃完全部）
        local r = rois.r100
        bench("B.pixel_scan_miss.r100", 10, function()
            for y = r[2], r[2] + r[4] - 21 do
                for x = r[1], r[1] + r[3] - 21 do
                    if check_pixels(miss, x, y) then return end
                end
            end
        end)

        -- C. wait_until 內（影格固定）
        vision.wait_until(function()
            for _, k in ipairs({ 1, 5, 10 }) do
                local pts = points(k)
                local w, h = extent(pts)
                bench("C.pixel.k" .. k, 200, function() check_pixels(pts, SX, SY) end)
                bench("C.colors.k" .. k, 200, function() vision.find({ colors = pts, roi = { SX, SY, w, h } }) end)
            end
            bench("C.colors_miss.full", 100, function() vision.find({ colors = miss, roi = rois.full }) end)
            return true
        end)
    """.trimIndent()

    /** 與畫面上的色塊一模一樣：右下沒有色塊的那格是 puppet 的背景色。 */
    private fun swatchPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(PuppetSwatch.SIZE, PuppetSwatch.SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.DKGRAY)
        PuppetSwatch.draw(canvas, 0, 0)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private companion object {
        const val TAG = "ColorBench"
    }
}
