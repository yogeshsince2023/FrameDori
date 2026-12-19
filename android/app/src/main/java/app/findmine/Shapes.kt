package app.findmine

import kotlin.math.abs

/** A choice in the shape filter: a name and the width:height ratios it takes (above 1 is landscape, below 1 portrait). */
class Shape(val name: String, val ratios: List<Float>) {
    /** Same 3% tolerance as the PC app, so a 1920x1088 photo still counts as 16:9. */
    fun fits(ratio: Float) = ratios.any { abs(ratio / it - 1f) <= TOLERANCE }
    companion object { const val TOLERANCE = 0.03f }
}

/** The same platforms and shapes as the PC app's Sort (library.PLATFORMS), plus a custom shape. */
object Shapes {
    private fun ratio(text: String) = text.split(":").let { it[0].toFloat() / it[1].toFloat() }
    private fun of(name: String, vararg shapes: String) = Shape(name, shapes.map(::ratio))

    val platforms = listOf(
        of("Instagram", "9:16", "4:5", "1:1"), of("Facebook", "9:16", "4:5", "1:1", "16:9"),
        of("YouTube", "16:9", "9:16"), of("TikTok", "9:16"), of("LinkedIn", "1:1", "4:5", "16:9"))
    val sizes = listOf("9:16", "4:5", "1:1", "3:4", "2:3", "16:9", "3:2", "4:3", "1.91:1").map { of(it, it) }

    /** Width and height as typed (1080 and 1920, or 1.25 and 1). Null when either is missing, zero or not a number. */
    fun custom(w: String, h: String): Shape? {
        val a = w.trim().toFloatOrNull() ?: return null
        val b = h.trim().toFloatOrNull() ?: return null
        if (!(a > 0f && b > 0f) || a.isInfinite() || b.isInfinite()) return null
        val whole = a == a.toLong().toFloat() && b == b.toLong().toFloat()
        val name = if (whole) gcd(a.toLong(), b.toLong()).let { "${a.toLong() / it}:${b.toLong() / it}" } else "${num(a)}:${num(b)}"
        return Shape(name, listOf(a / b))
    }

    private fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)
    private fun num(v: Float) = if (v == v.toLong().toFloat()) v.toLong().toString() else v.toString()
}
