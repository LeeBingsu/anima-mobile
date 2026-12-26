package app.anima.phone.data

import java.math.BigDecimal
import java.math.RoundingMode

/** 고친 글과, 다시 골라 둘 범위 */
data class Emphasized(val text: String, val start: Int, val end: Int)

private val WEIGHTED = Regex("""\((.*):([+-]?\d*\.?\d+)\)""", RegexOption.DOT_MATCHES_ALL)

/**
 * 고른 글(고르지 않았으면 커서가 있는 태그)의 강도를 [tenths]×0.1만큼 바꾼다: `smile` → `(smile:1.1)` → `(smile:1.2)`. 1이 되면 괄호를 벗긴다.
 * 바꿀 것이 없으면 null
 */
fun emphasize(text: String, start: Int, end: Int, tenths: Int): Emphasized? {
    var from = minOf(start, end)
    var to = maxOf(start, end)
    if (from == to) {
        val slot = TagSlot.at(text, from) ?: return null
        from = slot.start
        to = slot.end
    } else {
        while (from < to && text[from].isWhitespace()) from++
        while (to > from && text[to - 1].isWhitespace()) to--
    }
    if (from == to) return null
    // 고른 것이 이미 "(글:1.2)"의 안쪽이면 괄호까지 넓힌다
    var open = from
    var close = to
    if (WEIGHTED.matchEntire(text.substring(from, to)) == null && from > 0 && text[from - 1] == '(' && (from < 2 || text[from - 2] != '\\')) {
        Regex(""":[+-]?\d*\.?\d+\)""").matchAt(text, to)?.let {
            open = from - 1
            close = it.range.last + 1
        }
    }
    val old = WEIGHTED.matchEntire(text.substring(open, close))
    val body = old?.groupValues?.get(1) ?: text.substring(from, to)
    val weight = ((old?.groupValues?.get(2)?.toBigDecimalOrNull() ?: BigDecimal.ONE) + BigDecimal(tenths).movePointLeft(1))
        .setScale(2, RoundingMode.HALF_UP).stripTrailingZeros()
    if (weight < BigDecimal("0.1") || weight > BigDecimal("5")) return null
    val plain = weight.compareTo(BigDecimal.ONE) == 0
    val next = if (plain) body else "($body:${weight.toPlainString()})"
    val at = open + if (plain) 0 else 1
    return Emphasized(text.substring(0, open) + next + text.substring(close), at, at + body.length)
}
