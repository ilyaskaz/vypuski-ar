package kz.vypuski.ar.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Параметры камеры для кадра: фокус и главная точка в пикселях. */
class Intr(val fx: Double, val fy: Double, val cx: Double, val cy: Double)

/** Положение камеры: точка мира Xw переходит в систему камеры как Xc = r * Xw + t. r — 3x3 построчно. */
class CamPose(val r: DoubleArray, val t: DoubleArray)

/**
 * Чистая математика привязки по меткам на полу. Без Android и OpenCV, чтобы тот же код
 * работал на iOS и проверялся тестами. Единицы: метры и радианы.
 *
 * Система координат меток: A в начале, ось X от A к B, ось Z вверх, пол — плоскость Z = 0.
 * Система камеры как в OpenCV: X вправо, Y вниз, Z вперёд.
 */
object Geometry {

    /** Знаки углов метки в порядке OpenCV: левый верхний, правый верхний, правый нижний, левый нижний. */
    val CORNER_SIGNS = arrayOf(
        doubleArrayOf(-1.0, 1.0), doubleArrayOf(1.0, 1.0), doubleArrayOf(1.0, -1.0), doubleArrayOf(-1.0, -1.0)
    )

    /**
     * Координаты трёх меток по расстояниям между их центрами.
     * side = +1: C слева от линии A→B (если стоять на A и смотреть на B), -1: справа.
     * Возвращает null, если такого треугольника не бывает или метки почти на одной прямой.
     */
    fun triangle(ab: Double, ac: Double, bc: Double, side: Int): Array<DoubleArray>? {
        if (ab <= 0 || ac <= 0 || bc <= 0) return null
        if (ab + ac <= bc || ab + bc <= ac || ac + bc <= ab) return null
        val x = (ab * ab + ac * ac - bc * bc) / (2 * ab)
        val h2 = ac * ac - x * x
        if (h2 <= 0) return null
        val h = sqrt(h2)
        if (h < 0.05 * ab) return null
        return arrayOf(doubleArrayOf(0.0, 0.0, 0.0), doubleArrayOf(ab, 0.0, 0.0), doubleArrayOf(x, side * h, 0.0))
    }

    /** Четыре угла метки на полу: центр c, разворот yaw вокруг вертикали, сторона size. */
    fun worldCorners(c: DoubleArray, yaw: Double, size: Double): Array<DoubleArray> {
        val h = size / 2
        val cs = cos(yaw)
        val sn = sin(yaw)
        return Array(4) { k ->
            val x = CORNER_SIGNS[k][0] * h
            val y = CORNER_SIGNS[k][1] * h
            doubleArrayOf(c[0] + x * cs - y * sn, c[1] + x * sn + y * cs, 0.0)
        }
    }

    fun sub(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])
    fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    fun norm(a: DoubleArray) = sqrt(dot(a, a))
    fun cross(a: DoubleArray, b: DoubleArray) =
        doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    fun unit(a: DoubleArray): DoubleArray {
        val n = norm(a)
        return doubleArrayOf(a[0] / n, a[1] / n, a[2] / n)
    }

    fun mean(p: Array<DoubleArray>): DoubleArray {
        val m = DoubleArray(3)
        for (q in p) for (i in 0..2) m[i] += q[i] / p.size
        return m
    }

    /** r * v */
    fun mul(r: DoubleArray, v: DoubleArray) = doubleArrayOf(
        r[0] * v[0] + r[1] * v[1] + r[2] * v[2],
        r[3] * v[0] + r[4] * v[1] + r[5] * v[2],
        r[6] * v[0] + r[7] * v[1] + r[8] * v[2]
    )

    /** rᵀ * v */
    fun mulT(r: DoubleArray, v: DoubleArray) = doubleArrayOf(
        r[0] * v[0] + r[3] * v[1] + r[6] * v[2],
        r[1] * v[0] + r[4] * v[1] + r[7] * v[2],
        r[2] * v[0] + r[5] * v[1] + r[8] * v[2]
    )

    /** a * bᵀ для матриц 3x3 */
    private fun mulABt(a: DoubleArray, b: DoubleArray): DoubleArray {
        val o = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) {
            var s = 0.0
            for (k in 0..2) s += a[i * 3 + k] * b[j * 3 + k]
            o[i * 3 + j] = s
        }
        return o
    }

    /** Тройка осей по трём точкам; оси записаны столбцами. */
    private fun frame(p0: DoubleArray, p1: DoubleArray, p2: DoubleArray): DoubleArray {
        val e1 = unit(sub(p1, p0))
        val e3 = unit(cross(e1, sub(p2, p0)))
        val e2 = cross(e3, e1)
        return doubleArrayOf(e1[0], e2[0], e3[0], e1[1], e2[1], e3[1], e1[2], e2[2], e3[2])
    }

    /**
     * Грубое положение камеры по трём точкам: pw — в системе меток, qc — те же точки в системе камеры.
     * Дальше оно уточняется по всем углам меток.
     */
    fun initPose(pw: Array<DoubleArray>, qc: Array<DoubleArray>): CamPose {
        val r = mulABt(frame(qc[0], qc[1], qc[2]), frame(pw[0], pw[1], pw[2]))
        val rm = mul(r, mean(pw))
        val qm = mean(qc)
        return CamPose(r, doubleArrayOf(qm[0] - rm[0], qm[1] - rm[1], qm[2] - rm[2]))
    }

    /** Смотрит ли ось Z мира (вверх от пола) в сторону камеры. Точка q — любая точка пола в системе камеры. */
    fun floorFacesCamera(pose: CamPose, q: DoubleArray): Boolean {
        val up = doubleArrayOf(pose.r[2], pose.r[5], pose.r[8])
        return -dot(up, q) > 0
    }

    /** Положение камеры в системе меток. */
    fun cameraCentre(pose: CamPose): DoubleArray {
        val o = mulT(pose.r, pose.t)
        return doubleArrayOf(-o[0], -o[1], -o[2])
    }

    fun project(pose: CamPose, k: Intr, p: DoubleArray): DoubleArray {
        val c = mul(pose.r, p)
        val z = c[2] + pose.t[2]
        return doubleArrayOf(k.fx * (c[0] + pose.t[0]) / z + k.cx, k.fy * (c[1] + pose.t[1]) / z + k.cy)
    }

    /** Точка пола (Z = 0), в которую смотрит пиксель (u, v). null, если луч в пол не попадает. */
    fun floorPoint(pose: CamPose, k: Intr, u: Double, v: Double): DoubleArray? {
        val d = mulT(pose.r, doubleArrayOf((u - k.cx) / k.fx, (v - k.cy) / k.fy, 1.0))
        val o = cameraCentre(pose)
        if (abs(d[2]) < 1e-9) return null
        val lam = -o[2] / d[2]
        if (lam <= 0) return null
        return doubleArrayOf(o[0] + lam * d[0], o[1] + lam * d[1], 0.0)
    }

    /**
     * Разворот и центр метки на полу по её четырём углам на кадре (c8 = u0, v0, u1, v1, ...).
     * Возвращает (yaw, x, y) или null.
     */
    fun yawAndCentre(pose: CamPose, k: Intr, c8: DoubleArray): DoubleArray? {
        val p = Array(4) { floorPoint(pose, k, c8[2 * it], c8[2 * it + 1]) ?: return null }
        val dx = (p[1][0] - p[0][0]) + (p[2][0] - p[3][0])
        val dy = (p[1][1] - p[0][1]) + (p[2][1] - p[3][1])
        return doubleArrayOf(
            atan2(dy, dx),
            (p[0][0] + p[1][0] + p[2][0] + p[3][0]) / 4,
            (p[0][1] + p[1][1] + p[2][1] + p[3][1]) / 4
        )
    }

    /** Среднеквадратичная невязка в пикселях. */
    fun reprojRms(pose: CamPose, k: Intr, world: List<DoubleArray>, img: List<DoubleArray>): Double {
        var s = 0.0
        for (i in world.indices) {
            val uv = project(pose, k, world[i])
            val du = uv[0] - img[i][0]
            val dv = uv[1] - img[i][1]
            s += du * du + dv * dv
        }
        return sqrt(s / world.size)
    }

    /** Среднее нескольких углов с учётом перехода через 180°. */
    fun circularMean(a: List<Double>): Double {
        var s = 0.0
        var c = 0.0
        for (x in a) {
            s += sin(x)
            c += cos(x)
        }
        return atan2(s, c)
    }

    /** Кватернион (x, y, z, w) по матрице поворота. */
    fun quatFromR(r: DoubleArray): DoubleArray {
        val tr = r[0] + r[4] + r[8]
        val q = DoubleArray(4)
        if (tr > 0) {
            val s = sqrt(tr + 1.0) * 2
            q[3] = s / 4; q[0] = (r[7] - r[5]) / s; q[1] = (r[2] - r[6]) / s; q[2] = (r[3] - r[1]) / s
        } else if (r[0] > r[4] && r[0] > r[8]) {
            val s = sqrt(1.0 + r[0] - r[4] - r[8]) * 2
            q[3] = (r[7] - r[5]) / s; q[0] = s / 4; q[1] = (r[1] + r[3]) / s; q[2] = (r[2] + r[6]) / s
        } else if (r[4] > r[8]) {
            val s = sqrt(1.0 + r[4] - r[0] - r[8]) * 2
            q[3] = (r[2] - r[6]) / s; q[0] = (r[1] + r[3]) / s; q[1] = s / 4; q[2] = (r[5] + r[7]) / s
        } else {
            val s = sqrt(1.0 + r[8] - r[0] - r[4]) * 2
            q[3] = (r[3] - r[1]) / s; q[0] = (r[2] + r[6]) / s; q[1] = (r[5] + r[7]) / s; q[2] = s / 4
        }
        return q
    }
}
