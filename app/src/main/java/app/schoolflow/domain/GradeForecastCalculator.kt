package app.schoolflow.domain

import app.schoolflow.data.GradeEntity
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.math.RoundingMode

internal data class GradePlan(val fives: BigInteger, val fours: BigInteger) {
    val total: BigInteger get() = fives + fours
}

internal sealed interface GradeForecast {
    val target: Double

    data class Reached(override val target: Double, val currentAverage: Double) : GradeForecast
    data class Achievable(
        override val target: Double,
        val plans: List<GradePlan>,
        val projectedAverage: Double,
        val resultingGrade: Int
    ) : GradeForecast

    data class Impossible(
        override val target: Double,
        val bestAchievable: Double,
        val maxFuture: Int
    ) : GradeForecast
}

internal fun calculateGradeForecast(
    grades: List<GradeEntity>,
    weighted: Boolean,
    target: Double,
    thresholds: List<Double>,
    futureWeight: Double? = null,
    maxFuture: Int = 60
): GradeForecast {
    require(target.isFinite() && target in 1.0..5.0)
    require(futureWeight == null || futureWeight.isFinite() && futureWeight > 0)
    require(maxFuture > 0)
    val context = MathContext.DECIMAL128
    val goal = BigDecimal.valueOf(target)
    var sum = BigDecimal.ZERO
    var weight = BigDecimal.ZERO
    var count = 0
    grades.forEach { grade ->
        val value = grade.numericValue ?: return@forEach
        if (!grade.weight.isFinite() || grade.weight <= 0) return@forEach
        val w = if (weighted) BigDecimal.valueOf(grade.weight) else BigDecimal.ONE
        weight += w
        sum += w * value.toBigDecimal()
        count++
    }
    val weightNumerator = when {
        !weighted -> BigDecimal.ONE
        futureWeight != null -> BigDecimal.valueOf(futureWeight)
        count > 0 -> weight
        else -> BigDecimal.ONE
    }
    val weightDenominator = if (weighted && futureWeight == null && count > 0) count.toBigDecimal() else BigDecimal.ONE
    val five = BigDecimal.valueOf(5)
    val four = BigDecimal.valueOf(4)
    val remaining = (goal * weight - sum) * weightDenominator
    if (count > 0 && remaining.signum() <= 0) {
        return GradeForecast.Reached(target, sum.divide(weight, context).toDouble())
    }
    fun projected(plan: GradePlan): Double {
        val added = five * plan.fives.toBigDecimal() + four * plan.fours.toBigDecimal()
        val projectedSum = sum * weightDenominator + added * weightNumerator
        val projectedWeight = weight * weightDenominator + plan.total.toBigDecimal() * weightNumerator
        return projectedSum.divide(projectedWeight, context).toDouble()
    }
    if (count == 0) {
        return GradeForecast.Achievable(target, listOf(GradePlan(BigInteger.ONE, BigInteger.ZERO)), 5.0,
            predictedGrade(5.0, thresholds))
    }
    if (target == 5.0) {
        val best = projected(GradePlan(maxFuture.toBigInteger(), BigInteger.ZERO))
        return GradeForecast.Impossible(target, best, maxFuture)
    }

    val gain5 = (five - goal) * weightNumerator
    val gain4 = (four - goal) * weightNumerator
    fun ceil(numerator: BigDecimal, denominator: BigDecimal): BigInteger =
        numerator.divide(denominator, 0, RoundingMode.CEILING).toBigIntegerExact()
    val onlyFives = ceil(remaining, gain5)
    val primary = GradePlan(onlyFives, BigInteger.ZERO)
    val alternatives = mutableListOf<GradePlan>()
    if (gain4.signum() > 0) {
        val onlyFours = ceil(remaining, gain4)
        alternatives += GradePlan(BigInteger.ZERO, onlyFours)
        // Adding a four can save at most one five, so these are the shortest mixed plans.
        alternatives += (1..2).map(Int::toBigInteger).filter { it < onlyFours }.map { fours ->
            GradePlan(ceil(remaining - gain4 * fours.toBigDecimal(), gain5), fours)
        }
    }
    val estimate = projected(primary)
    return GradeForecast.Achievable(target, (listOf(primary) + alternatives).sortedBy { it.total },
        estimate, predictedGrade(estimate, thresholds))
}

