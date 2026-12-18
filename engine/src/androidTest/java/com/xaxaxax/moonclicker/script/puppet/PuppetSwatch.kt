package com.xaxaxax.moonclicker.script.puppet

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream

/**
 * 彩色圖樣：紅、綠、藍三個實心色塊排成 L 形——紅在左上，右邊與下面各一塊。實心、不反鋸齒，
 * 每個像素都是 [COLORS] 裡的值；黑白的 [PuppetMarker] 測不出色彩通道的問題，要靠它。
 */
internal object PuppetSwatch {
    const val CELL = 20
    const val SIZE = CELL * 2

    /** 左上、右上、左下三塊的 `0xRRGGBB`。 */
    val COLORS = intArrayOf(0xE53935, 0x43A047, 0x1E88E5)

    /** 每塊相對圖樣左上角的位置。 */
    private val CELLS = listOf(0 to 0, CELL to 0, 0 to CELL)

    private val paint = Paint().apply { isAntiAlias = false }

    /**
     * 與畫面上的圖樣一模一樣的模板 PNG：右下沒有色塊的那格是 puppet 的背景色。Bitmap 存成的 PNG
     * 帶 alpha，`imread` 讀出來是 BGRA。
     */
    fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.DKGRAY)
        draw(canvas, 0, 0)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    fun draw(canvas: Canvas, left: Int, top: Int) {
        CELLS.forEachIndexed { i, (dx, dy) ->
            paint.color = COLORS[i] or 0xFF000000.toInt()
            canvas.drawRect(
                (left + dx).toFloat(), (top + dy).toFloat(),
                (left + dx + CELL).toFloat(), (top + dy + CELL).toFloat(),
                paint,
            )
        }
    }
}
