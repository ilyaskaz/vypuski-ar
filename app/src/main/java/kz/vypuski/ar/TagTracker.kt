package kz.vypuski.ar

import kz.vypuski.ar.core.CamPose
import kz.vypuski.ar.core.Geometry
import kz.vypuski.ar.core.Intr
import org.opencv.calib3d.Calib3d
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import org.opencv.core.Point3
import org.opencv.objdetect.ArucoDetector
import org.opencv.objdetect.DetectorParameters
import org.opencv.objdetect.Objdetect
import kotlin.math.hypot

/**
 * Поиск трёх меток (A = №0, B = №1, C = №2) на кадре и расчёт положения камеры по ним.
 *
 * Работа в два шага:
 *  1. «Фиксация»: по кадрам, где видны все три метки, определяется, с какой стороны лежит C,
 *     и разворот каждого листа на полу. После этого известны все 12 углов меток.
 *  2. Каждый следующий кадр: положение камеры считается сразу по всем видимым углам.
 */
class TagTracker(private val tagSize: Double, private val ab: Double, private val ac: Double, private val bc: Double) {

    class Detection(val id: Int, val c: DoubleArray)

    class Located(
        val pose: CamPose,
        val tags: Int,
        val rmsPx: Double,
        val misfitMm: Double,
        val misfitTag: Int
    )

    private val detector: ArucoDetector
    private val noDistortion = MatOfDouble()

    private var fixSide = 0
    private val fixYaws = Array(3) { ArrayList<Double>() }

    @Volatile var fixed = false
        private set
    @Volatile var side = 1
        private set
    @Volatile var centres: Array<DoubleArray> = Geometry.triangle(ab, ac, bc, 1)!!
        private set
    @Volatile var yaws = DoubleArray(3)
        private set
    val fixProgress: Int get() = fixYaws[0].size

    init {
        val params = DetectorParameters()
        params.set_cornerRefinementMethod(Objdetect.CORNER_REFINE_SUBPIX)
        detector = ArucoDetector(Objdetect.getPredefinedDictionary(Objdetect.DICT_APRILTAG_36h11), params)
    }

    /** Находит метки №0–2 на чёрно-белом кадре. */
    fun detect(gray: Mat): List<Detection> {
        val corners = ArrayList<Mat>()
        val ids = Mat()
        val out = ArrayList<Detection>()
        try {
            detector.detectMarkers(gray, corners, ids)
            val n = corners.size
            if (n == 0) return out
            val idArr = IntArray(n)
            ids.get(0, 0, idArr)
            for (i in 0 until n) {
                val id = idArr[i]
                if (id !in 0..2 || out.any { it.id == id }) continue
                val f = FloatArray(8)
                corners[i].get(0, 0, f)
                out.add(Detection(id, DoubleArray(8) { f[it].toDouble() }))
            }
        } finally {
            for (m in corners) m.release()
            ids.release()
        }
        return out
    }

    private fun cameraMatrix(k: Intr): Mat {
        val m = Mat(3, 3, CvType.CV_64F)
        m.put(0, 0, k.fx, 0.0, k.cx, 0.0, k.fy, k.cy, 0.0, 0.0, 1.0)
        return m
    }

    /** Положение камеры по точкам пола. guess — начальное приближение; без него берётся решение для плоскости. */
    private fun solve(world: List<DoubleArray>, img: List<DoubleArray>, k: Intr, guess: CamPose?): CamPose? {
        val obj = MatOfPoint3f(*Array(world.size) { Point3(world[it][0], world[it][1], world[it][2]) })
        val pts = MatOfPoint2f(*Array(img.size) { Point(img[it][0], img[it][1]) })
        val km = cameraMatrix(k)
        val rvec = Mat()
        val tvec = Mat()
        val rm = Mat(3, 3, CvType.CV_64F)
        try {
            if (guess == null) {
                if (!Calib3d.solvePnP(obj, pts, km, noDistortion, rvec, tvec, false, Calib3d.SOLVEPNP_IPPE)) return null
            } else {
                rm.put(0, 0, *guess.r)
                Calib3d.Rodrigues(rm, rvec)
                tvec.create(3, 1, CvType.CV_64F)
                tvec.put(0, 0, *guess.t)
            }
            if (!Calib3d.solvePnP(obj, pts, km, noDistortion, rvec, tvec, true, Calib3d.SOLVEPNP_ITERATIVE)) return null
            Calib3d.Rodrigues(rvec, rm)
            val r = DoubleArray(9)
            rm.get(0, 0, r)
            val t = DoubleArray(3)
            tvec.get(0, 0, t)
            if (r.any { it.isNaN() } || t.any { it.isNaN() } || t[2] <= 0) return null
            return CamPose(r, t)
        } catch (e: Exception) {
            return null
        } finally {
            obj.release(); pts.release(); km.release(); rvec.release(); tvec.release(); rm.release()
        }
    }

    /** Центр одной метки в системе камеры (по её четырём углам и известному размеру). */
    private fun tagCentreInCamera(c8: DoubleArray, k: Intr): DoubleArray? {
        val h = tagSize / 2
        val obj = MatOfPoint3f(Point3(-h, h, 0.0), Point3(h, h, 0.0), Point3(h, -h, 0.0), Point3(-h, -h, 0.0))
        val pts = MatOfPoint2f(*Array(4) { Point(c8[2 * it], c8[2 * it + 1]) })
        val km = cameraMatrix(k)
        val rvec = Mat()
        val tvec = Mat()
        try {
            if (!Calib3d.solvePnP(obj, pts, km, noDistortion, rvec, tvec, false, Calib3d.SOLVEPNP_IPPE_SQUARE)) return null
            val t = DoubleArray(3)
            tvec.get(0, 0, t)
            return if (t.any { it.isNaN() } || t[2] <= 0) null else t
        } catch (e: Exception) {
            return null
        } finally {
            obj.release(); pts.release(); km.release(); rvec.release(); tvec.release()
        }
    }

    private fun cornerList(c8: DoubleArray): List<DoubleArray> = List(4) { doubleArrayOf(c8[2 * it], c8[2 * it + 1]) }

    /**
     * Один кадр фиксации. Нужны все три метки. Возвращает true, когда набрано достаточно кадров
     * и привязка зафиксирована.
     */
    @Synchronized
    fun fixFrame(dets: List<Detection>, k: Intr): Boolean {
        val d = Array(3) { id -> dets.firstOrNull { it.id == id } ?: return false }
        val qc = Array(3) { tagCentreInCamera(d[it].c, k) ?: return false }

        var s = 1
        var pw = Geometry.triangle(ab, ac, bc, s) ?: return false
        var pose = Geometry.initPose(pw, qc)
        if (!Geometry.floorFacesCamera(pose, qc[0])) {
            s = -1
            pw = Geometry.triangle(ab, ac, bc, s) ?: return false
            pose = Geometry.initPose(pw, qc)
        }

        val img = ArrayList<DoubleArray>()
        for (i in 0..2) img.addAll(cornerList(d[i].c))
        val yw = DoubleArray(3)
        var world: List<DoubleArray> = emptyList()
        for (iter in 0 until 4) {
            for (i in 0..2) yw[i] = (Geometry.yawAndCentre(pose, k, d[i].c) ?: return false)[0]
            val w = ArrayList<DoubleArray>()
            for (i in 0..2) w.addAll(Geometry.worldCorners(pw[i], yw[i], tagSize))
            world = w
            pose = solve(world, img, k, pose) ?: return false
        }
        if (Geometry.reprojRms(pose, k, world, img) > MAX_RMS_PX) return false

        if (s != fixSide) {
            fixSide = s
            for (l in fixYaws) l.clear()
        }
        for (i in 0..2) fixYaws[i].add(yw[i])
        if (fixYaws[0].size < FIX_FRAMES) return false

        side = s
        centres = pw
        yaws = DoubleArray(3) { Geometry.circularMean(fixYaws[it]) }
        fixed = true
        resetFixProgress()
        return true
    }

    @Synchronized
    fun resetFixProgress() {
        fixSide = 0
        for (l in fixYaws) l.clear()
    }

    @Synchronized
    fun unfix() {
        fixed = false
        resetFixProgress()
    }

    /** Положение камеры по видимым меткам после фиксации. Нужно не меньше двух меток. */
    @Synchronized
    fun locate(dets: List<Detection>, k: Intr): Located? {
        if (!fixed || dets.size < 2) return null
        val pw = centres
        val yw = yaws
        val world = ArrayList<DoubleArray>()
        val img = ArrayList<DoubleArray>()
        for (det in dets) {
            world.addAll(Geometry.worldCorners(pw[det.id], yw[det.id], tagSize))
            img.addAll(cornerList(det.c))
        }
        val pose = solve(world, img, k, null) ?: return null
        if (Geometry.cameraCentre(pose)[2] <= 0) return null
        val rms = Geometry.reprojRms(pose, k, world, img)
        if (rms > MAX_RMS_PX) return null
        var worst = 0.0
        var worstTag = -1
        for (det in dets) {
            val yc = Geometry.yawAndCentre(pose, k, det.c) ?: continue
            val mm = hypot(yc[1] - pw[det.id][0], yc[2] - pw[det.id][1]) * 1000
            if (mm > worst) {
                worst = mm
                worstTag = det.id
            }
        }
        return Located(pose, dets.size, rms, worst, worstTag)
    }

    companion object {
        const val FIX_FRAMES = 12
        const val MAX_RMS_PX = 4.0
    }
}
