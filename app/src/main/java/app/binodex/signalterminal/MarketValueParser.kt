package app.binodex.signalterminal

import java.util.Locale

internal object MarketValueParser {
    private val expiryPattern = Regex(
        """(\d+)\s*(s|sec(?:ond(?:s)?)?|m|min(?:ute(?:s)?)?|h|hr|час(?:а|ов)?|мин(?:ута|уты|ут)?|сек(?:унда|унды|унд)?)""",
        RegexOption.IGNORE_CASE
    )

    fun normalizePair(value: String): String =
        value.uppercase(Locale.ROOT).filter(Char::isLetterOrDigit)

    fun durationMs(label: String): Long? {
        val match = expiryPattern.find(label) ?: return null
        val amount = match.groupValues[1].toLongOrNull() ?: return null
        val unit = match.groupValues[2].lowercase(Locale.ROOT)
        val multiplier = when {
            unit.startsWith("s") || unit.startsWith("sec") || unit.startsWith("сек") -> 1_000L
            unit.startsWith("h") || unit.startsWith("hr") || unit.startsWith("час") -> 3_600_000L
            else -> 60_000L
        }
        return amount * multiplier
    }
}
