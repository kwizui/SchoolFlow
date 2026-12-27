package app.schoolflow.diary

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

internal fun meshListPayload(element: JsonElement, requireComplete: Boolean = false): JsonArray? {
    if (element is JsonArray) return element
    val envelope = element as? JsonObject ?: return null
    if (requireComplete && (envelope["next"]?.let { it !is JsonNull && (it as? JsonPrimitive)?.content?.isNotBlank() != false } == true ||
        (envelope["has_more"] as? JsonPrimitive)?.booleanOrNull == true
    )) return null
    val rows = listOf("payload", "response", "data", "items").firstNotNullOfOrNull { key ->
        envelope[key]?.let { meshListPayload(it, requireComplete) }
    } ?: return null
    val declaredTotals = listOf("total", "total_count").mapNotNull { (envelope[it] as? JsonPrimitive)?.intOrNull }
    return rows.takeIf { !requireComplete || declaredTotals.all { it in 0..rows.size } }
}
