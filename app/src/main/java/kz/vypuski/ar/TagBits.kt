package kz.vypuski.ar.core

/**
 * Рисунок меток AprilTag 36h11 (№ 0–7) в том виде, как их знает OpenCV (DICT_APRILTAG_36h11).
 * 64 бита = 8x8 клеток построчно, включая чёрную рамку; 1 — белая клетка.
 * Получено скриптом tools/three_tag_check/three_tag_check.py.
 */
object TagBits {
    private val BITS = longArrayOf(
        0x0010340A0C5C5600L, 0x00485A0C1E743600L, 0x0038104802247600L, 0x000C264A72704E00L,
        0x002202287A1E2E00L, 0x001A386A36461E00L, 0x0050205C4A344000L, 0x0014703A14301000L
    )

    val count: Int get() = BITS.size

    /** true — клетка белая. row и col от 0 до 7, отсчёт от левого верхнего угла. */
    fun white(id: Int, row: Int, col: Int): Boolean =
        ((BITS[id] ushr (63 - (row * 8 + col))) and 1L) == 1L
}
