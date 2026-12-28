package kz.vypuski.ar

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import kz.vypuski.ar.core.TagBits
import java.io.OutputStream

/** PDF с метками AprilTag 36h11: по одной на лист A4, с перекрестием в центре и контрольной линейкой. */
object TagPdf {
    private const val PT = 72f / 25.4f          // точек PDF в одном миллиметре
    private const val PAGE_W_MM = 210f
    private const val PAGE_H_MM = 297f

    fun write(out: OutputStream, sizeMm: Float, ids: IntArray, names: Array<String>) {
        val doc = PdfDocument()
        try {
            for (n in ids.indices) {
                val info = PdfDocument.PageInfo.Builder(Math.round(PAGE_W_MM * PT), Math.round(PAGE_H_MM * PT), n + 1).create()
                val page = doc.startPage(info)
                drawPage(page.canvas, sizeMm, ids[n], names[n])
                doc.finishPage(page)
            }
            doc.writeTo(out)
        } finally {
            doc.close()
        }
    }

    private fun drawPage(c: Canvas, sizeMm: Float, id: Int, name: String) {
        val fill = Paint().apply { style = Paint.Style.FILL; isAntiAlias = false }
        val line = Paint().apply { style = Paint.Style.STROKE; isAntiAlias = true }
        val text = Paint().apply { isAntiAlias = true; color = Color.BLACK }

        val cell = sizeMm / 8f
        val x0 = (PAGE_W_MM - sizeMm) / 2f
        val y0 = 78f
        val cx = x0 + sizeMm / 2f
        val cy = y0 + sizeMm / 2f

        // заголовок
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 30f
        c.drawText("Метка $name", 15f * PT, 24f * PT, text)
        text.typeface = Typeface.DEFAULT
        text.textSize = 11f
        c.drawText("Выпуски AR · AprilTag 36h11 · № $id", 15f * PT, 32f * PT, text)
        c.drawText("Печатать в масштабе 100 % («Фактический размер»), без подгонки по размеру листа.", 15f * PT, 39f * PT, text)
        c.drawText("Чёрный квадрат должен быть %.0f мм. Измерьте линейкой и впишите в приложение.".format(sizeMm), 15f * PT, 45f * PT, text)

        // метка: чёрный квадрат, поверх — белые клетки
        fill.color = Color.BLACK
        c.drawRect(x0 * PT, y0 * PT, (x0 + sizeMm) * PT, (y0 + sizeMm) * PT, fill)
        fill.color = Color.WHITE
        for (row in 0..7) {
            var col = 0
            while (col < 8) {
                if (!TagBits.white(id, row, col)) { col++; continue }
                var end = col
                while (end + 1 < 8 && TagBits.white(id, row, end + 1)) end++
                c.drawRect(
                    (x0 + col * cell) * PT, (y0 + row * cell) * PT,
                    (x0 + (end + 1) * cell) * PT, (y0 + (row + 1) * cell) * PT, fill
                )
                col = end + 1
            }
        }

        // перекрестие в центре и риски на осях снаружи
        line.color = Color.RED
        line.strokeWidth = 0.25f * PT
        c.drawLine((cx - 6f) * PT, cy * PT, (cx + 6f) * PT, cy * PT, line)
        c.drawLine(cx * PT, (cy - 6f) * PT, cx * PT, (cy + 6f) * PT, line)
        val a = sizeMm / 2f + cell * 0.75f
        val b = a + 7f
        c.drawLine((cx - b) * PT, cy * PT, (cx - a) * PT, cy * PT, line)
        c.drawLine((cx + a) * PT, cy * PT, (cx + b) * PT, cy * PT, line)
        c.drawLine(cx * PT, (cy - b) * PT, cx * PT, (cy - a) * PT, line)
        c.drawLine(cx * PT, (cy + a) * PT, cx * PT, (cy + b) * PT, line)

        // контрольная линейка 100 мм
        val ry = 268f
        val rx = (PAGE_W_MM - 100f) / 2f
        line.color = Color.BLACK
        line.strokeWidth = 0.2f * PT
        c.drawLine(rx * PT, ry * PT, (rx + 100f) * PT, ry * PT, line)
        for (i in 0..10) {
            val h = if (i % 5 == 0) 5f else 3f
            c.drawLine((rx + i * 10f) * PT, ry * PT, (rx + i * 10f) * PT, (ry - h) * PT, line)
        }
        text.textSize = 10f
        c.drawText("0", (rx - 1f) * PT, (ry + 5f) * PT, text)
        c.drawText("100 мм", (rx + 96f) * PT, (ry + 5f) * PT, text)
        c.drawText("Контрольная линейка: между крайними рисками должно быть ровно 100 мм.", 15f * PT, 279f * PT, text)
        c.drawText("Расстояния между метками измеряйте от красного перекрестия до перекрестия.", 15f * PT, 285f * PT, text)
    }
}
