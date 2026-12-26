package app.anima.phone.backend

import android.util.Size
import kotlin.math.abs
import kotlin.math.ln

/**
 * 직접 적은 크기. 모델은 32의 배수이고 1024×1024만큼의 화소(4,096토큰)까지만 그리므로,
 * 비율이 가장 가까운 크기로 그린 뒤([toDraw]) 남는 가장자리를 자르고 늘이거나 줄여 적은 크기에 맞춘다.
 */
object AnySize {
    const val MIN = 256
    const val MAX = 3072
    private const val MAX_RATIO = 3
    private const val UNIT = 32
    private const val MAX_DRAWN_SIDE = 1792
    private const val MAX_DRAWN_AREA = 1024 * 1024

    /** 쓸 수 없는 까닭. 쓸 수 있으면 null */
    fun problem(size: Size): String? = when {
        minOf(size.width, size.height) < MIN || maxOf(size.width, size.height) > MAX -> "가로와 세로는 ${MIN}부터 ${MAX}까지 쓸 수 있습니다."
        maxOf(size.width, size.height) > MAX_RATIO * minOf(size.width, size.height) -> "긴 쪽은 짧은 쪽의 ${MAX_RATIO}배까지 쓸 수 있습니다."
        else -> null
    }

    /** [size]를 만들려고 모델이 실제로 그릴 크기. 바로 그릴 수 있는 크기면 그대로다 */
    fun toDraw(size: Size): Size {
        val sides = MIN..MAX_DRAWN_SIDE step UNIT
        return sides.flatMap { w -> sides.filter { h -> w * h <= MAX_DRAWN_AREA }.map { h -> Size(w, h) } }.minBy { cost(it, size) }
    }

    /** 잘라 내는 넓이의 비율 + 늘이거나 줄이는 정도 */
    private fun cost(drawn: Size, size: Size): Double {
        val scale = maxOf(size.width.toDouble() / drawn.width, size.height.toDouble() / drawn.height)
        val kept = size.width.toDouble() * size.height / (scale * scale * drawn.width * drawn.height)
        return (1 - kept) + 0.5 * abs(ln(scale))
    }
}
