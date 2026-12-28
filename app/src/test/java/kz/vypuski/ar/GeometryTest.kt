package kz.vypuski.ar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class GeometryTest {
    private val k = Intr(1500.0, 1500.0, 960.0, 540.0)

    /** Камера в точке pos смотрит на target; ось Z мира — вверх. */
    private fun lookAt(pos: DoubleArray, target: DoubleArray): CamPose {
        val f = Geometry.unit(Geometry.sub(target, pos))
        val r = Geometry.unit(Geometry.cross(f, doubleArrayOf(0.0, 0.0, 1.0)))
        val d = Geometry.cross(f, r)
        val m = doubleArrayOf(r[0], r[1], r[2], d[0], d[1], d[2], f[0], f[1], f[2])
        val t = Geometry.mul(m, pos)
        return CamPose(m, doubleArrayOf(-t[0], -t[1], -t[2]))
    }

    private fun toCam(p: CamPose, x: DoubleArray): DoubleArray {
        val c = Geometry.mul(p.r, x)
        return doubleArrayOf(c[0] + p.t[0], c[1] + p.t[1], c[2] + p.t[2])
    }

    @Test
    fun triangleFromDistances() {
        val t = Geometry.triangle(3.0, 4.0, 5.0, 1)!!
        assertEquals(3.0, t[1][0], 1e-9)
        assertEquals(0.0, t[2][0], 1e-9)
        assertEquals(4.0, t[2][1], 1e-9)
        assertEquals(-4.0, Geometry.triangle(3.0, 4.0, 5.0, -1)!![2][1], 1e-9)
    }

    @Test
    fun impossibleTriangleIsRejected() {
        assertNull(Geometry.triangle(1.0, 1.0, 3.0, 1))
        assertNull(Geometry.triangle(2.0, 1.0, 1.0, 1))
        assertNull(Geometry.triangle(2.0, 1.001, 1.0, 1))
    }

    @Test
    fun cornersOrder() {
        val c = Geometry.worldCorners(doubleArrayOf(1.0, 2.0, 0.0), 0.0, 0.2)
        assertEquals(0.9, c[0][0], 1e-9); assertEquals(2.1, c[0][1], 1e-9)
        assertEquals(1.1, c[1][0], 1e-9); assertEquals(2.1, c[1][1], 1e-9)
        assertEquals(1.1, c[2][0], 1e-9); assertEquals(1.9, c[2][1], 1e-9)
        assertEquals(0.9, c[3][0], 1e-9); assertEquals(1.9, c[3][1], 1e-9)
    }

    @Test
    fun initPoseRecoversCamera() {
        val pose = lookAt(doubleArrayOf(-1.5, -2.0, 1.6), doubleArrayOf(0.8, 0.7, 0.0))
        val pw = Geometry.triangle(2.0, 1.8, 2.6, 1)!!
        val qc = Array(3) { toCam(pose, pw[it]) }
        val est = Geometry.initPose(pw, qc)
        for (i in 0..8) assertEquals(pose.r[i], est.r[i], 1e-9)
        for (i in 0..2) assertEquals(pose.t[i], est.t[i], 1e-9)
        assertTrue(Geometry.floorFacesCamera(est, qc[0]))
    }

    @Test
    fun mirroredLayoutIsDetected() {
        val pose = lookAt(doubleArrayOf(-1.5, -2.0, 1.6), doubleArrayOf(0.8, 0.7, 0.0))
        val real = Geometry.triangle(2.0, 1.8, 2.6, -1)!!
        val qc = Array(3) { toCam(pose, real[it]) }
        val wrong = Geometry.initPose(Geometry.triangle(2.0, 1.8, 2.6, 1)!!, qc)
        assertFalse(Geometry.floorFacesCamera(wrong, qc[0]))
        val right = Geometry.initPose(real, qc)
        assertTrue(Geometry.floorFacesCamera(right, qc[0]))
    }

    @Test
    fun floorPointInvertsProjection() {
        val pose = lookAt(doubleArrayOf(1.0, -2.0, 1.5), doubleArrayOf(0.5, 0.5, 0.0))
        val p = doubleArrayOf(0.3, 0.9, 0.0)
        val uv = Geometry.project(pose, k, p)
        val back = Geometry.floorPoint(pose, k, uv[0], uv[1])
        assertNotNull(back)
        assertEquals(p[0], back!![0], 1e-9)
        assertEquals(p[1], back[1], 1e-9)
    }

    @Test
    fun yawAndCentreFromCorners() {
        val pose = lookAt(doubleArrayOf(1.0, -2.0, 1.5), doubleArrayOf(0.5, 0.5, 0.0))
        val centre = doubleArrayOf(0.4, 0.6, 0.0)
        val corners = Geometry.worldCorners(centre, 0.7, 0.15)
        val c8 = DoubleArray(8)
        for (i in 0..3) {
            val uv = Geometry.project(pose, k, corners[i])
            c8[2 * i] = uv[0]; c8[2 * i + 1] = uv[1]
        }
        val r = Geometry.yawAndCentre(pose, k, c8)!!
        assertEquals(0.7, r[0], 1e-9)
        assertEquals(0.4, r[1], 1e-9)
        assertEquals(0.6, r[2], 1e-9)
        assertEquals(0.0, Geometry.reprojRms(pose, k, corners.toList(), List(4) { doubleArrayOf(c8[2 * it], c8[2 * it + 1]) }), 1e-9)
    }

    @Test
    fun cameraCentre() {
        val pos = doubleArrayOf(1.0, -2.0, 1.5)
        val c = Geometry.cameraCentre(lookAt(pos, doubleArrayOf(0.0, 0.0, 0.0)))
        for (i in 0..2) assertEquals(pos[i], c[i], 1e-9)
    }

    @Test
    fun quaternion() {
        val id = Geometry.quatFromR(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
        assertEquals(1.0, id[3], 1e-12)
        val z90 = Geometry.quatFromR(doubleArrayOf(0.0, -1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0))
        assertEquals(sqrt(0.5), z90[2], 1e-12)
        assertEquals(sqrt(0.5), z90[3], 1e-12)
        val x180 = Geometry.quatFromR(doubleArrayOf(1.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, 0.0, -1.0))
        assertEquals(1.0, x180[0], 1e-12)
        assertEquals(0.0, x180[3], 1e-12)
    }

    @Test
    fun circularMeanAcrossWrap() {
        val m = Geometry.circularMean(listOf(Math.PI - 0.1, -Math.PI + 0.1))
        assertEquals(Math.PI, kotlin.math.abs(m), 1e-9)
    }

    @Test
    fun tagBitsHaveBlackBorder() {
        for (id in 0 until TagBits.count) for (i in 0..7) {
            assertFalse(TagBits.white(id, 0, i)); assertFalse(TagBits.white(id, 7, i))
            assertFalse(TagBits.white(id, i, 0)); assertFalse(TagBits.white(id, i, 7))
        }
    }
}
