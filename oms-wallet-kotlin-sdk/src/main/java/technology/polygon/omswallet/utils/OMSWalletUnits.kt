package technology.polygon.omswallet.utils

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Divides [value] by 10^[decimals] and formats it as a decimal string.
 *
 * Trailing fractional zeros are removed from the returned value.
 */
fun formatUnits(
    value: BigInteger,
    decimals: Int,
): String {
    require(decimals >= 0) { "decimals must be non-negative" }
    // Handled apart: not every platform's BigDecimal strips the zeros of a zero.
    if (value.signum() == 0) return "0"
    return BigDecimal(value, decimals).stripTrailingZeros().toPlainString()
}

/**
 * Multiplies the decimal string [value] by 10^[decimals].
 *
 * Fractional precision beyond [decimals] is rounded to the nearest base unit,
 * matching viem's `parseUnits` behavior.
 */
fun parseUnits(
    value: String,
    decimals: Int,
): BigInteger {
    require(decimals >= 0) { "decimals must be non-negative" }
    require(DECIMAL_PATTERN.matches(value)) { "Invalid decimal number: $value" }
    // HALF_UP rounds a tie away from zero for both signs.
    return BigDecimal(value).movePointRight(decimals).setScale(0, RoundingMode.HALF_UP).toBigInteger()
}

private val DECIMAL_PATTERN = Regex("-?(?:\\d+(?:\\.\\d*)?|\\.\\d+)")
