package kz.vypuski.ar

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kz.vypuski.ar.core.Geometry
import kotlin.math.max
import kotlin.math.min

/** Данные из формы. Все размеры в метрах. */
class Setup(
    val tag: Double, val ab: Double, val ac: Double, val bc: Double,
    val fL: Double, val fW: Double, val fH: Double, val dx: Double, val dy: Double
) {
    /** Текст ошибки или null, если всё в порядке. */
    fun validate(): String? {
        if (!(tag >= 0.05 && tag <= 0.5)) return "Размер метки должен быть от 50 до 500 мм"
        if (!(ab > 0 && ac > 0 && bc > 0)) return "Впишите все три расстояния между метками"
        if (Geometry.triangle(ab, ac, bc, 1) == null)
            return "С такими расстояниями треугольник не получается, или метки лежат почти на одной прямой. Перемерьте."
        if (!(fL > 0 && fW > 0 && fH > 0)) return "Впишите длину, ширину и высоту фундамента"
        return null
    }

    companion object {
        const val PREFS = "vypuski_tags"
        val KEYS = arrayOf("tag", "ab", "ac", "bc", "fL", "fW", "fH", "dx", "dy")
        val DEFAULTS = arrayOf("150", "2000", "2000", "2828", "2000", "2000", "1000", "300", "300")

        fun parse(s: String?): Double {
            val t = (s ?: "").replace(" ", "").replace("\u00A0", "").replace(',', '.').trim()
            return t.toDoubleOrNull() ?: Double.NaN
        }

        fun load(sp: SharedPreferences): Setup {
            val v = DoubleArray(KEYS.size) { parse(sp.getString(KEYS[it], DEFAULTS[it])) / 1000.0 }
            return Setup(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8])
        }
    }
}

/** Экран настройки: размеры, расстояния между метками, PDF с метками, план сверху. */
class SetupActivity : Activity() {
    private lateinit var sp: SharedPreferences
    private val fields = ArrayList<EditText>()
    private lateinit var plan: PlanView
    private var d = 1f

    private fun dp(v: Float) = Math.round(v * d)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sp = getSharedPreferences(Setup.PREFS, MODE_PRIVATE)
        d = resources.displayMetrics.density

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(0xFFEEF2F6.toInt())
        scroll.fitsSystemWindows = true
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(12f), dp(12f), dp(12f), dp(24f))
        scroll.addView(root)

        val title = TextView(this)
        title.text = "Выпуски AR  ·  v$VERSION"
        title.textSize = 20f
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(0xFF2F6FAE.toInt())
        title.setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
        root.addView(title)
        note(root, "Проверка неподвижности: три метки на полу, модель прямоугольного фундамента.")

        val cPrint = card(root, "1. Метки")
        note(cPrint, "Создайте PDF и напечатайте три листа A4 в масштабе 100 %. Приклейте листы к полу скотчем, чтобы лежали ровно: "
                + "A — у ближнего угла, B и C — в разные стороны от него. Измерьте линейкой чёрный квадрат и впишите его размер.")
        val pdf = bigButton("Создать PDF с метками A, B, C", 0xFF5B9BD5.toInt())
        cPrint.addView(pdf, rowLp(52f))
        row(cPrint, arrayOf("Чёрный квадрат, мм"), intArrayOf(0))

        val cDist = card(root, "2. Расстояния между метками")
        note(cDist, "Рулеткой, от красного перекрестия до перекрестия, в миллиметрах.")
        row(cDist, arrayOf("A — B", "A — C", "B — C"), intArrayOf(1, 2, 3))

        val cF = card(root, "3. Фундамент (модель)")
        row(cF, arrayOf("Длина вдоль A→B, мм", "Ширина в сторону C, мм", "Высота, мм"), intArrayOf(4, 5, 6))
        note(cF, "Где стоит ближний угол фундамента относительно метки A, мм")
        row(cF, arrayOf("Отступ вдоль A→B", "Отступ в сторону C"), intArrayOf(7, 8))

        val cPlan = card(root, "План сверху")
        plan = PlanView(this)
        cPlan.addView(plan, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260f)))
        note(cPlan, "На плане C нарисована слева от линии A→B. С какой стороны она лежит на самом деле, приложение определит по камере.")

        val start = bigButton("Открыть камеру", 0xFF2F6FAE.toInt())
        root.addView(start, rowLp(58f))

        pdf.setOnClickListener { makePdf() }
        start.setOnClickListener {
            save()
            val err = Setup.load(sp).validate()
            if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            else startActivity(Intent(this, LiveActivity::class.java))
        }

        setContentView(scroll)
        refreshPlan()
    }

    override fun onPause() {
        super.onPause()
        save()
    }

    private fun save() {
        val e = sp.edit()
        for (i in fields.indices) e.putString(Setup.KEYS[i], fields[i].text.toString())
        e.apply()
    }

    private fun current(): Setup {
        val v = DoubleArray(fields.size) { Setup.parse(fields[it].text.toString()) / 1000.0 }
        return Setup(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8])
    }

    private fun refreshPlan() {
        if (fields.size == Setup.KEYS.size) plan.show(current())
    }

    private fun makePdf() {
        try {
            val values = ContentValues()
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, "Metki_Vypuski_AR.pdf")
            values.put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("нет доступа к папке «Загрузки»")
            val os = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("файл не открылся")
            os.use { TagPdf.write(it, 150f, intArrayOf(0, 1, 2), arrayOf("A", "B", "C")) }
            Toast.makeText(this, "PDF сохранён в «Загрузки»: Metki_Vypuski_AR.pdf", Toast.LENGTH_LONG).show()
            try {
                val view = Intent(Intent.ACTION_VIEW)
                view.setDataAndType(uri, "application/pdf")
                view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(view)
            } catch (e: Exception) {
                // нет программы для просмотра PDF — файл всё равно лежит в «Загрузках»
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось создать PDF: " + e.message, Toast.LENGTH_LONG).show()
        }
    }

    // ---------- элементы формы ----------
    private fun card(root: LinearLayout, title: String): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.setColor(Color.WHITE)
        bg.cornerRadius = dp(14f).toFloat()
        c.background = bg
        c.setPadding(dp(12f), dp(10f), dp(12f), dp(12f))
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(10f)
        root.addView(c, lp)
        val t = TextView(this)
        t.text = title
        t.textSize = 16f
        t.typeface = Typeface.DEFAULT_BOLD
        t.setTextColor(Color.WHITE)
        val tb = GradientDrawable()
        tb.setColor(0xFF5B9BD5.toInt())
        tb.cornerRadius = dp(6f).toFloat()
        t.background = tb
        t.setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        val tl = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        tl.bottomMargin = dp(8f)
        c.addView(t, tl)
        return c
    }

    private fun note(parent: LinearLayout, text: String) {
        val t = TextView(this)
        t.text = text
        t.textSize = 13f
        t.setTextColor(0xFF5D6B78.toInt())
        t.setPadding(dp(2f), dp(6f), dp(2f), dp(4f))
        parent.addView(t)
    }

    private fun bigButton(text: String, color: Int): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 17f
        b.isAllCaps = false
        b.setTextColor(Color.WHITE)
        val bg = GradientDrawable()
        bg.setColor(color)
        bg.cornerRadius = dp(12f).toFloat()
        b.background = bg
        return b
    }

    private fun rowLp(h: Float): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h))
        lp.topMargin = dp(8f)
        return lp
    }

    /** Строка полей. keyIdx — номера полей в Setup.KEYS; поля должны добавляться по порядку номеров. */
    private fun row(parent: LinearLayout, labels: Array<String>, keyIdx: IntArray) {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        for (i in labels.indices) {
            val cell = LinearLayout(this)
            cell.orientation = LinearLayout.VERTICAL
            val cl = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (i > 0) cl.leftMargin = dp(6f)
            val l = TextView(this)
            l.text = labels[i]
            l.textSize = 12f
            l.setTextColor(0xFF2F6FAE.toInt())
            l.gravity = Gravity.CENTER
            l.minLines = 2
            cell.addView(l)
            val e = EditText(this)
            e.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            e.setText(sp.getString(Setup.KEYS[keyIdx[i]], Setup.DEFAULTS[keyIdx[i]]))
            e.textSize = 18f
            e.typeface = Typeface.DEFAULT_BOLD
            e.gravity = Gravity.CENTER
            e.setTextColor(0xFF1C2733.toInt())
            val bg = GradientDrawable()
            bg.setColor(0xFFEECB66.toInt())
            bg.cornerRadius = dp(6f).toFloat()
            e.background = bg
            e.setPadding(dp(4f), dp(12f), dp(4f), dp(12f))
            e.setSelectAllOnFocus(true)
            e.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { refreshPlan() }
            })
            cell.addView(e, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            r.addView(cell, cl)
            fields.add(e)
        }
        parent.addView(r)
    }

    /** План сверху: метки A, B, C и контур фундамента. */
    class PlanView(c: Context) : View(c) {
        private var s: Setup? = null
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)

        fun show(setup: Setup) {
            s = setup
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val st = s ?: return
            val tri = if (st.validate() == null) Geometry.triangle(st.ab, st.ac, st.bc, 1) else null
            p.style = Paint.Style.FILL
            p.textSize = height / 14f
            if (tri == null) {
                p.color = 0xFFC62828.toInt()
                canvas.drawText("Проверьте размеры", width * 0.1f, height * 0.5f, p)
                return
            }
            val xs = doubleArrayOf(tri[0][0], tri[1][0], tri[2][0], st.dx, st.dx + st.fL)
            val ys = doubleArrayOf(tri[0][1], tri[1][1], tri[2][1], st.dy, st.dy + st.fW)
            var x0 = xs[0]; var x1 = xs[0]; var y0 = ys[0]; var y1 = ys[0]
            for (i in xs.indices) {
                x0 = min(x0, xs[i]); x1 = max(x1, xs[i]); y0 = min(y0, ys[i]); y1 = max(y1, ys[i])
            }
            val pad = height * 0.12f
            val k = min((width - 2 * pad) / (x1 - x0).toFloat(), (height - 2 * pad) / (y1 - y0).toFloat())
            val ox = (width - k * (x1 - x0).toFloat()) / 2f
            val oy = (height - k * (y1 - y0).toFloat()) / 2f
            fun px(x: Double) = ox + k * (x - x0).toFloat()
            fun py(y: Double) = height - oy - k * (y - y0).toFloat()      // ось Y на плане — вверх

            p.color = 0x40FFC400
            canvas.drawRect(px(st.dx), py(st.dy + st.fW), px(st.dx + st.fL), py(st.dy), p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = height / 120f
            p.color = 0xFFE0A800.toInt()
            canvas.drawRect(px(st.dx), py(st.dy + st.fW), px(st.dx + st.fL), py(st.dy), p)

            p.color = 0xFF90A4AE.toInt()
            canvas.drawLine(px(tri[0][0]), py(tri[0][1]), px(tri[1][0]), py(tri[1][1]), p)
            canvas.drawLine(px(tri[0][0]), py(tri[0][1]), px(tri[2][0]), py(tri[2][1]), p)
            canvas.drawLine(px(tri[1][0]), py(tri[1][1]), px(tri[2][0]), py(tri[2][1]), p)

            val names = arrayOf("A", "B", "C")
            val half = max(k * st.tag.toFloat() / 2f, height / 60f)
            for (i in 0..2) {
                val x = px(tri[i][0])
                val y = py(tri[i][1])
                p.style = Paint.Style.FILL
                p.color = 0xFF1C2733.toInt()
                canvas.drawRect(x - half, y - half, x + half, y + half, p)
                canvas.drawText(names[i], x + half * 1.4f, y - half * 1.2f, p)
            }
        }
    }

    companion object {
        const val VERSION = "6.0-тест1"
    }
}
