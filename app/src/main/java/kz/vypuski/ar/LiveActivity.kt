package kz.vypuski.ar

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Camera
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import kz.vypuski.ar.core.Geometry
import kz.vypuski.ar.core.Intr
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Экран камеры. Телефон (ARCore) следит за своим движением, а положение модели в каждом кадре
 * уточняется по меткам на полу. Пока метки видны, модель держится за них, а не за память телефона.
 */
class LiveActivity : Activity(), GLSurfaceView.Renderer {

    // ---------- интерфейс ----------
    private lateinit var glView: GLSurfaceView
    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var btnFix: Button
    private lateinit var btnCorr: Button
    private val ui = Handler(Looper.getMainLooper())
    private var d = 1f

    // ---------- ARCore и расчёт ----------
    private var session: Session? = null
    private var installRequested = false
    private lateinit var setup: Setup
    private lateinit var tracker: TagTracker
    private var openCvOk = false
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    // ---------- состояние (пишет поток расчёта, читает поток рисования) ----------
    @Volatile private var alignment: Pose? = null        // система меток -> мир ARCore
    @Volatile private var refPoint = floatArrayOf(0f, 0f, 0f)
    @Volatile private var fixRequested = false
    @Volatile private var correctionOn = true
    @Volatile private var seenMask = 0
    @Volatile private var tagsSeen = 0
    @Volatile private var lastTagTime = 0L
    @Volatile private var rmsPx = 0.0
    @Volatile private var misfitMm = 0.0
    @Volatile private var misfitTag = -1
    @Volatile private var correctionMm = 0.0
    @Volatile private var driftMm = -1.0
    @Volatile private var driftSec = 0.0
    @Volatile private var modelVersion = 0
    @Volatile private var camTracking = false
    @Volatile private var imageInfo = ""

    // ---------- OpenGL (только поток рисования) ----------
    private var camTex = -1
    private var progBg = 0
    private var progModel = 0
    private var bgPos = 0
    private var bgUv = 0
    private var bgTex = 0
    private var mPos = 0
    private var mMvp = 0
    private var mColor = 0
    private val ndc = fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val uv = fb(FloatArray(8))
    private var uvReady = false
    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val mm = FloatArray(16)
    private val vp = FloatArray(16)
    private val mvp = FloatArray(16)
    private var vw = 1
    private var vh = 1
    private var geomChanged = true
    private var frameNo = 0
    private var model: SceneModel? = null
    private var builtVersion = -1

    private fun dp(v: Float) = Math.round(v * d)

    // =====================================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        d = resources.displayMetrics.density
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setup = Setup.load(getSharedPreferences(Setup.PREFS, MODE_PRIVATE))
        if (setup.validate() != null) {
            finish()
            return
        }
        openCvOk = try {
            OpenCVLoader.initLocal()
        } catch (e: Throwable) {
            Log.e(TAG, "opencv", e)
            false
        }
        if (openCvOk) tracker = TagTracker(setup.tag, setup.ab, setup.ac, setup.bc)

        val root = FrameLayout(this)
        glView = GLSurfaceView(this)
        glView.preserveEGLContextOnPause = true
        glView.setEGLContextClientVersion(2)
        glView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        glView.setRenderer(this)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        root.addView(glView, FrameLayout.LayoutParams(-1, -1))

        val top = LinearLayout(this)
        top.orientation = LinearLayout.VERTICAL
        top.setBackgroundColor(0xB0000000.toInt())
        top.setPadding(dp(12f), dp(30f), dp(12f), dp(8f))
        status = text(top, 18f, true)
        info = text(top, 14f, false)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundColor(0xC0000000.toInt())
        panel.setPadding(dp(8f), dp(8f), dp(8f), dp(14f))
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        btnFix = button("🔒 Зафиксировать 3 метки", 0xFF00C853.toInt(), Color.WHITE)
        panel.addView(btnFix, rowLp(58f))
        btnCorr = button("Коррекция по меткам: ВКЛ", 0xFFEECB66.toInt(), Color.BLACK)
        panel.addView(btnCorr, rowLp(52f))
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        panel.addView(row, rowLp(50f))
        val reset = button("⟲ Сброс", 0xFFDFE6EE.toInt(), Color.BLACK)
        val exit = button("Выход", 0xFFDFE6EE.toInt(), Color.BLACK)
        row.addView(reset, cellLp())
        row.addView(exit, cellLp())

        btnFix.setOnClickListener {
            if (openCvOk) {
                tracker.resetFixProgress()
                fixRequested = true
            }
        }
        btnCorr.setOnClickListener {
            correctionOn = !correctionOn
            btnCorr.text = if (correctionOn) "Коррекция по меткам: ВКЛ" else "Коррекция по меткам: ВЫКЛ"
        }
        reset.setOnClickListener {
            if (openCvOk) tracker.unfix()
            fixRequested = false
            alignment = null
            lastTagTime = 0L
            driftMm = -1.0
        }
        exit.setOnClickListener { finish() }

        setContentView(root)
        status.text = "Запуск камеры…"
    }

    private fun text(parent: LinearLayout, size: Float, bold: Boolean): TextView {
        val t = TextView(this)
        t.setTextColor(Color.WHITE)
        t.textSize = size
        if (bold) t.typeface = Typeface.DEFAULT_BOLD
        parent.addView(t)
        return t
    }

    private fun button(s: String, bgColor: Int, fg: Int): Button {
        val b = Button(this)
        b.text = s
        b.isAllCaps = false
        b.textSize = 17f
        b.setTextColor(fg)
        val bg = GradientDrawable()
        bg.setColor(bgColor)
        bg.cornerRadius = dp(10f).toFloat()
        b.background = bg
        b.setPadding(dp(4f), 0, dp(4f), 0)
        return b
    }

    private fun rowLp(h: Float): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(-1, dp(h))
        lp.topMargin = dp(6f)
        return lp
    }

    private fun cellLp(): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        lp.leftMargin = dp(3f)
        lp.rightMargin = dp(3f)
        return lp
    }

    // =====================================================================
    override fun onResume() {
        super.onResume()
        if (!::glView.isInitialized) return
        if (session == null) {
            try {
                val st = ArCoreApk.getInstance().requestInstall(this, !installRequested)
                if (st == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true
                    return
                }
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
                    return
                }
                val ses = Session(this)
                // самый крупный кадр для распознавания меток
                var best: CameraConfig? = null
                for (c in ses.getSupportedCameraConfigs(CameraConfigFilter(ses))) {
                    val cur = best
                    if (cur == null || c.imageSize.width * c.imageSize.height > cur.imageSize.width * cur.imageSize.height) best = c
                }
                val chosen = best
                if (chosen != null) ses.setCameraConfig(chosen)
                val c = Config(ses)
                c.setUpdateMode(Config.UpdateMode.LATEST_CAMERA_IMAGE)
                c.setPlaneFindingMode(Config.PlaneFindingMode.DISABLED)
                c.setFocusMode(Config.FocusMode.FIXED)
                c.setLightEstimationMode(Config.LightEstimationMode.DISABLED)
                c.setDepthMode(Config.DepthMode.DISABLED)
                ses.configure(c)
                session = ses
            } catch (e: Throwable) {
                Log.e(TAG, "session", e)
                status.text = "Не удалось запустить AR"
                info.text = e.javaClass.simpleName + (if (e.message != null) ": " + e.message else "") +
                        "\nПроверьте «Сервисы Google Play для AR» в Play Маркете."
                session = null
                return
            }
        }
        try {
            session?.resume()
        } catch (e: Throwable) {
            status.text = "Камера занята другим приложением — закройте его и откройте снова"
            session = null
            return
        }
        glView.onResume()
    }

    override fun onPause() {
        super.onPause()
        val s = session
        if (s != null) {
            glView.onPause()
            s.pause()
        }
    }

    override fun onDestroy() {
        worker.shutdownNow()
        session?.close()
        session = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Без доступа к камере приложение не работает", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    // =====================================================================
    // Расчёт по кадру (отдельный поток)
    private fun process(data: ByteArray, w: Int, h: Int, k: Intr, camPose: Pose) {
        val gray = Mat(h, w, CvType.CV_8UC1)
        val dets: List<TagTracker.Detection>
        try {
            gray.put(0, 0, data)
            dets = tracker.detect(gray)
        } finally {
            gray.release()
        }
        var mask = 0
        for (det in dets) mask = mask or (1 shl det.id)
        seenMask = mask
        tagsSeen = dets.size
        val now = SystemClock.elapsedRealtime()

        if (fixRequested) {
            if (dets.size == 3 && tracker.fixFrame(dets, k)) {
                val s = tracker.side
                refPoint = floatArrayOf(
                    (setup.dx + setup.fL / 2).toFloat(), (s * (setup.dy + setup.fW / 2)).toFloat(), (setup.fH / 2).toFloat()
                )
                alignment = null
                lastTagTime = 0L
                driftMm = -1.0
                correctionMm = 0.0
                modelVersion++
                fixRequested = false
            }
            return
        }
        if (!tracker.fixed) return
        val loc = tracker.locate(dets, k) ?: return
        rmsPx = loc.rmsPx
        misfitMm = loc.misfitMm
        misfitTag = loc.misfitTag

        val q = Geometry.quatFromR(loc.pose.r)
        val tcw = Pose(
            floatArrayOf(loc.pose.t[0].toFloat(), loc.pose.t[1].toFloat(), loc.pose.t[2].toFloat()),
            floatArrayOf(q[0].toFloat(), q[1].toFloat(), q[2].toFloat(), q[3].toFloat())
        )
        // мир ARCore <- камера ARCore <- камера OpenCV <- система меток
        val measured = camPose.compose(CV_TO_GL).compose(tcw)
        val old = alignment
        if (old == null) {
            alignment = measured
            correctionMm = 0.0
        } else {
            val a = measured.transformPoint(refPoint)
            val b = old.transformPoint(refPoint)
            val dx = a[0] - b[0]
            val dy = a[1] - b[1]
            val dz = a[2] - b[2]
            val mmNow = sqrt((dx * dx + dy * dy + dz * dz).toDouble()) * 1000
            val last = lastTagTime
            if (last != 0L && now - last > 1500) {
                driftMm = mmNow
                driftSec = (now - last) / 1000.0
            }
            correctionMm = correctionMm * 0.8 + mmNow * 0.2
            if (correctionOn) {
                alignment = if (mmNow > 150) measured
                else Pose.makeInterpolated(old, measured, if (loc.tags >= 3) 0.25f else 0.1f)
            }
        }
        lastTagTime = now
    }

    /** Берёт чёрно-белый кадр у ARCore и отдаёт его на расчёт, если прошлый расчёт уже закончен. */
    private fun submit(frame: Frame, cam: Camera) {
        if (!busy.compareAndSet(false, true)) return
        var img: Image? = null
        var queued = false
        try {
            val image: Image = frame.acquireCameraImage()
            img = image
            val w = image.width
            val h = image.height
            val plane = image.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val data = ByteArray(w * h)
            if (rs == w) {
                buf.get(data, 0, min(buf.remaining(), w * h))
            } else {
                for (row in 0 until h) {
                    buf.position(row * rs)
                    buf.get(data, row * w, w)
                }
            }
            val ci = cam.imageIntrinsics
            val f = ci.focalLength
            val pp = ci.principalPoint
            val dims = ci.imageDimensions
            val sx = w.toDouble() / dims[0]
            val sy = h.toDouble() / dims[1]
            val k = Intr(f[0] * sx, f[1] * sy, pp[0] * sx, pp[1] * sy)
            val camPose = cam.pose
            imageInfo = "${w}×${h}"
            worker.execute {
                try {
                    process(data, w, h, k, camPose)
                } catch (e: Throwable) {
                    Log.e(TAG, "process", e)
                } finally {
                    busy.set(false)
                }
            }
            queued = true
        } catch (e: NotYetAvailableException) {
            // кадр ещё не готов — попробуем на следующем
        } catch (e: Throwable) {
            Log.w(TAG, "image", e)
        } finally {
            img?.close()
            if (!queued) busy.set(false)
        }
    }

    // =====================================================================
    // OpenGL
    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) Log.e(TAG, "shader: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private fun program(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.1f, 0.1f, 0.1f, 1f)
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        camTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        progBg = program(
            "attribute vec4 a_Pos; attribute vec2 a_Uv; varying vec2 v_Uv; void main(){ gl_Position = a_Pos; v_Uv = a_Uv; }",
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 v_Uv; uniform samplerExternalOES u_Tex;" +
                    " void main(){ gl_FragColor = texture2D(u_Tex, v_Uv); }"
        )
        bgPos = GLES20.glGetAttribLocation(progBg, "a_Pos")
        bgUv = GLES20.glGetAttribLocation(progBg, "a_Uv")
        bgTex = GLES20.glGetUniformLocation(progBg, "u_Tex")

        progModel = program(
            "uniform mat4 u_Mvp; attribute vec3 a_Pos; void main(){ gl_Position = u_Mvp * vec4(a_Pos, 1.0); }",
            "precision mediump float; uniform vec4 u_Color; void main(){ gl_FragColor = u_Color; }"
        )
        mPos = GLES20.glGetAttribLocation(progModel, "a_Pos")
        mMvp = GLES20.glGetUniformLocation(progModel, "u_Mvp")
        mColor = GLES20.glGetUniformLocation(progModel, "u_Color")
        uvReady = false
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        vw = width
        vh = height
        GLES20.glViewport(0, 0, width, height)
        geomChanged = true
    }

    @Suppress("DEPRECATION")
    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (camTex < 0) return
        try {
            if (geomChanged) {
                s.setDisplayGeometry(windowManager.defaultDisplay.rotation, vw, vh)
                geomChanged = false
            }
            s.setCameraTextureName(camTex)
            val frame = s.update()
            val cam = frame.camera

            // --- фон: кадр камеры ---
            if (frame.hasDisplayGeometryChanged() || !uvReady) {
                ndc.position(0)
                uv.position(0)
                frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, ndc, Coordinates2d.TEXTURE_NORMALIZED, uv)
                uvReady = true
            }
            if (frame.timestamp != 0L) {
                GLES20.glDisable(GLES20.GL_DEPTH_TEST)
                GLES20.glDisable(GLES20.GL_BLEND)
                GLES20.glUseProgram(progBg)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
                GLES20.glUniform1i(bgTex, 0)
                ndc.position(0)
                uv.position(0)
                GLES20.glEnableVertexAttribArray(bgPos)
                GLES20.glVertexAttribPointer(bgPos, 2, GLES20.GL_FLOAT, false, 0, ndc)
                GLES20.glEnableVertexAttribArray(bgUv)
                GLES20.glVertexAttribPointer(bgUv, 2, GLES20.GL_FLOAT, false, 0, uv)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(bgPos)
                GLES20.glDisableVertexAttribArray(bgUv)
            }

            camTracking = cam.trackingState == TrackingState.TRACKING
            if (camTracking && openCvOk && frame.timestamp != 0L) submit(frame, cam)

            // --- модель ---
            val a = alignment
            if (a != null && camTracking && !isHidden()) {
                val cur = model
                val m: SceneModel = if (cur == null || builtVersion != modelVersion) {
                    builtVersion = modelVersion
                    val made = SceneModel(setup, tracker.side, tracker.centres, tracker.yaws)
                    model = made
                    made
                } else cur
                cam.getProjectionMatrix(proj, 0, 0.05f, 100f)
                cam.getViewMatrix(view, 0)
                a.toMatrix(mm, 0)
                Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
                Matrix.multiplyMM(mvp, 0, vp, 0, mm, 0)
                GLES20.glUseProgram(progModel)
                GLES20.glUniformMatrix4fv(mMvp, 1, false, mvp, 0)
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                GLES20.glDisable(GLES20.GL_DEPTH_TEST)
                GLES20.glDisable(GLES20.GL_CULL_FACE)
                GLES20.glEnableVertexAttribArray(mPos)
                draw(GLES20.GL_TRIANGLES, m.faces, m.nFaces, 1f, 0.88f, 0.30f, 0.13f)
                GLES20.glLineWidth(max(3f, 1.5f * d))
                draw(GLES20.GL_LINES, m.edges, m.nEdges, 1f, 0.84f, 0f, 1f)
                GLES20.glLineWidth(max(2f, 1.2f * d))
                draw(GLES20.GL_LINES, m.tags, m.nTags, 0f, 0.90f, 0.46f, 1f)
                GLES20.glDisableVertexAttribArray(mPos)
                GLES20.glDisable(GLES20.GL_BLEND)
            }

            if (++frameNo % 6 == 0) postUi()
        } catch (e: Throwable) {
            Log.e(TAG, "frame", e)
        }
    }

    private fun draw(mode: Int, buf: FloatBuffer, n: Int, r: Float, g: Float, b: Float, a: Float) {
        if (n <= 0) return
        buf.position(0)
        GLES20.glVertexAttribPointer(mPos, 3, GLES20.GL_FLOAT, false, 0, buf)
        GLES20.glUniform4f(mColor, r, g, b, a)
        GLES20.glDrawArrays(mode, 0, n)
    }

    /** Метки не видны слишком долго — модель скрывается, чтобы не показывать уплывшее положение. */
    private fun isHidden(): Boolean {
        val last = lastTagTime
        return correctionOn && last != 0L && SystemClock.elapsedRealtime() - last > HIDE_AFTER_MS
    }

    // =====================================================================
    private fun postUi() {
        val now = SystemClock.elapsedRealtime()
        val mask = seenMask
        val n = tagsSeen
        val fixed = openCvOk && tracker.fixed
        val seen = StringBuilder("В кадре:")
        for (i in 0..2) seen.append("  ").append(NAMES[i]).append(if ((mask and (1 shl i)) != 0) " ✓" else " —")
        val st: String
        var inf: String
        if (!openCvOk) {
            st = "Не загрузился модуль распознавания меток"
            inf = "Переустановите приложение."
        } else if (!camTracking) {
            st = "Телефон ищет своё положение…"
            inf = "Медленно поводите камерой по предметам вокруг. Нужен свет и детали в кадре."
        } else if (!fixed && fixRequested) {
            st = "Фиксация… ${tracker.fixProgress} из ${TagTracker.FIX_FRAMES}"
            inf = "Держите телефон неподвижно, все три метки в кадре.\n$seen"
        } else if (!fixed) {
            st = "Наведите камеру на три метки"
            inf = "Встаньте у угла так, чтобы видеть A, B и C, и нажмите «Зафиксировать».\n$seen"
        } else {
            val last = lastTagTime
            val fresh = last != 0L && now - last < 700
            st = if (isHidden()) "Метки потеряны — модель скрыта"
            else if (!correctionOn) "Коррекция ВЫКЛ: модель на памяти телефона"
            else if (fresh && n >= 3) "По меткам ✓  (3 из 3)"
            else if (fresh) "Точность снижена: видно 2 метки"
            else if (last == 0L) "Зафиксировано. Наведите на метки"
            else String.format(Locale.US, "Точность снижена: меток нет %d с", (now - last) / 1000)
            val sb = StringBuilder(seen)
            if (fresh) {
                sb.append(String.format(Locale.US, "\nНевязка %.1f пикс · расхождение меток до %.0f мм", rmsPx, misfitMm))
                val mt = misfitTag
                if (misfitMm > 15 && mt in 0..2) sb.append("\n⚠ Проверьте расстояния или метку ").append(NAMES[mt])
                sb.append(String.format(Locale.US, if (correctionOn) "\nПоправка по меткам сейчас: %.0f мм" else "\nМодель ушла от меток на %.0f мм", correctionMm))
            }
            if (driftMm >= 0) sb.append(String.format(Locale.US, "\nУход без меток: %.0f мм за %.0f с", driftMm, driftSec))
            sb.append("\nC ").append(if (tracker.side > 0) "слева" else "справа").append(" от A→B · кадр ").append(imageInfo)
            inf = sb.toString()
        }
        val fixTxt = if (fixed) "🔓 Зафиксировать заново" else "🔒 Зафиксировать 3 метки"
        ui.post {
            status.text = st
            info.text = inf
            btnFix.text = fixTxt
        }
    }

    // =====================================================================
    /** Геометрия для рисования в системе меток: фундамент (грани и рёбра) и контуры самих меток. */
    private class SceneModel(p: Setup, side: Int, centres: Array<DoubleArray>, yaws: DoubleArray) {
        val faces: FloatBuffer
        val edges: FloatBuffer
        val tags: FloatBuffer
        val nFaces: Int
        val nEdges: Int
        val nTags: Int

        init {
            val x0 = p.dx.toFloat()
            val x1 = (p.dx + p.fL).toFloat()
            val ya = (side * p.dy).toFloat()
            val yb = (side * (p.dy + p.fW)).toFloat()
            val z1 = p.fH.toFloat()
            val c = arrayOf(
                floatArrayOf(x0, ya, 0f), floatArrayOf(x1, ya, 0f), floatArrayOf(x1, yb, 0f), floatArrayOf(x0, yb, 0f),
                floatArrayOf(x0, ya, z1), floatArrayOf(x1, ya, z1), floatArrayOf(x1, yb, z1), floatArrayOf(x0, yb, z1)
            )
            val f = ArrayList<Float>()
            val tri = intArrayOf(0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7, 0, 1, 5, 0, 5, 4, 1, 2, 6, 1, 6, 5, 2, 3, 7, 2, 7, 6, 3, 0, 4, 3, 4, 7)
            for (i in tri) for (v in c[i]) f.add(v)
            val e = ArrayList<Float>()
            val ln = intArrayOf(0, 1, 1, 2, 2, 3, 3, 0, 4, 5, 5, 6, 6, 7, 7, 4, 0, 4, 1, 5, 2, 6, 3, 7)
            for (i in ln) for (v in c[i]) e.add(v)

            val t = ArrayList<Float>()
            val z = 0.003f
            for (i in 0..2) {
                val k = Geometry.worldCorners(centres[i], yaws[i], p.tag)
                for (j in 0..3) {
                    val a = k[j]
                    val b = k[(j + 1) % 4]
                    t.add(a[0].toFloat()); t.add(a[1].toFloat()); t.add(z)
                    t.add(b[0].toFloat()); t.add(b[1].toFloat()); t.add(z)
                }
                // перекрестие через середины сторон, длиннее метки
                for (j in 0..1) {
                    val a = k[j]
                    val b = k[j + 1]
                    val o = k[(j + 2) % 4]
                    val q = k[(j + 3) % 4]
                    val mx1 = (a[0] + b[0]) / 2
                    val my1 = (a[1] + b[1]) / 2
                    val mx2 = (o[0] + q[0]) / 2
                    val my2 = (o[1] + q[1]) / 2
                    t.add((mx1 + (mx1 - mx2) * 0.3).toFloat()); t.add((my1 + (my1 - my2) * 0.3).toFloat()); t.add(z)
                    t.add((mx2 + (mx2 - mx1) * 0.3).toFloat()); t.add((my2 + (my2 - my1) * 0.3).toFloat()); t.add(z)
                }
            }
            faces = fb(f.toFloatArray()); nFaces = f.size / 3
            edges = fb(e.toFloatArray()); nEdges = e.size / 3
            tags = fb(t.toFloatArray()); nTags = t.size / 3
        }
    }

    companion object {
        private const val TAG = "VypuskiAR"
        private const val HIDE_AFTER_MS = 30_000L
        private val NAMES = arrayOf("A", "B", "C")
        /** Камера OpenCV (Y вниз, Z вперёд) -> камера ARCore (Y вверх, Z назад): поворот на 180° вокруг X. */
        private val CV_TO_GL: Pose = Pose.makeRotation(1f, 0f, 0f, 0f)

        private fun fb(a: FloatArray): FloatBuffer {
            val b = ByteBuffer.allocateDirect(max(a.size, 3) * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            b.put(a)
            b.position(0)
            return b
        }
    }
}
