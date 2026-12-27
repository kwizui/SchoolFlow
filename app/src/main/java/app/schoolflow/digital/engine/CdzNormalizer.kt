package app.schoolflow.digital.engine

import app.schoolflow.digital.DigitalSourceKind
import app.schoolflow.digital.MeshCdzApiClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

/**
 * Normalization layer translating raw provider statuses, CMS metadata, and parsed task structures
 * into stable internal [CdzMaterialKind] and [CdzQuestion] models.
 *
 * Key real-world МЭШ rule verified against live account data:
 * - `status = "Изучить"` on `/cms/materials/{uuid}/launch` is an informational study material
 *   (NOT an interactive test and NOT a hidden empty assignment).
 * - `status = "Пройти"` on `/exam/challenge/{id}` is an interactive challenge ЦДЗ.
 * - `status = "Пройти"` on `/cms/materials/{uuid}/launch` requires EOM-authenticated CMS resolution
 *   before deciding whether it hosts a native challenge or an external/unsupported resource.
 */
object CdzNormalizer {

    fun classifyMaterialKind(
        statusText: String,
        url: String,
        challengeId: String = "",
        isFizikonExternal: Boolean = false,
        sourceKind: DigitalSourceKind = DigitalSourceKind.OFFICIAL_LINK_ONLY,
        cmsTypeHint: String = ""
    ): CdzMaterialKind {
        if (isFizikonExternal || MeshCdzApiClient.isFizikonUrl(url)) {
            return CdzMaterialKind.EXTERNAL_PLATFORM
        }
        val derived = MeshCdzApiClient.derivePageUrl(url) ?: url
        val effectiveChallenge = challengeId.ifBlank { MeshCdzApiClient.challengeOf(derived).orEmpty() }
        val statusLower = statusText.trim().lowercase(Locale.ROOT)
        val typeLower = cmsTypeHint.trim().lowercase(Locale.ROOT)
        val isLearnStatus = statusLower == "изучить" || statusLower.contains("mode:learn") || statusLower == "learn"
        val isPassStatus = statusLower == "пройти" || statusLower.contains("execute") ||
            statusLower.contains("выполн") || statusLower.contains("вопрос") || statusLower.contains("задан")
        val isExplicitTestCms = typeLower in setOf(
            "test_specification", "homework_test", "digital_homework", "digital_task",
            "interactive_test", "quiz", "exam", "challenge", "cdz"
        ) || typeLower.contains("test")

        return when {
            sourceKind == DigitalSourceKind.DEMO_PRACTICE -> CdzMaterialKind.INTERACTIVE_CHALLENGE
            effectiveChallenge.isNotBlank() -> CdzMaterialKind.INTERACTIVE_CHALLENGE
            isExplicitTestCms -> CdzMaterialKind.CMS_INTERACTIVE
            derived.contains("/cms/materials/", ignoreCase = true) && isLearnStatus ->
                CdzMaterialKind.INFORMATIONAL_MATERIAL
            isLearnStatus && !isPassStatus -> CdzMaterialKind.INFORMATIONAL_MATERIAL
            derived.contains("/cms/materials/", ignoreCase = true) && isPassStatus ->
                CdzMaterialKind.CMS_INTERACTIVE
            MeshCdzApiClient.isLauncherUrl(url) && isPassStatus ->
                CdzMaterialKind.CMS_INTERACTIVE
            MeshCdzApiClient.isResolvableNativeUrl(url) -> CdzMaterialKind.CMS_INTERACTIVE
            url.isNotBlank() -> CdzMaterialKind.EXTERNAL_PLATFORM
            else -> CdzMaterialKind.UNKNOWN
        }
    }

    /** Returns true for real informational study materials that should show «Открыть», not «Пройти ЦДЗ». */
    fun isInformationalStudyMaterial(
        statusText: String,
        url: String,
        challengeId: String = "",
        isFizikonExternal: Boolean = false
    ): Boolean = classifyMaterialKind(
        statusText = statusText,
        url = url,
        challengeId = challengeId,
        isFizikonExternal = isFizikonExternal
    ) == CdzMaterialKind.INFORMATIONAL_MATERIAL

    /** Summarizes CMS v5 material metadata (`/cms/api/v5/materials/{uuid}`) cleanly without raw leaks. */
    fun extractCmsMaterialMeta(metaJson: JsonObject): CmsMaterialSummary {
        val type = (metaJson["type"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val typeName = (metaJson["type_name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val title = (metaJson["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val challengeId = (metaJson["challenge_id"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.all(Char::isDigit) && it.isNotBlank() }.orEmpty()
        val customMeta = metaJson["custom_meta"] as? JsonObject
        val specId = ((customMeta?.get("test_specification_id") ?: metaJson["test_specification_id"]) as? JsonPrimitive)
            ?.contentOrNull?.trim()?.takeIf { it.all(Char::isDigit) && it.isNotBlank() }.orEmpty()
        val candidateUrls = buildList {
            listOf("challenge_running_url", "launch_url", "activity_url", "url", "link").forEach { key ->
                (metaJson[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let(this::add)
            }
            (metaJson["urls"] as? JsonArray)?.filterIsInstance<JsonObject>()?.forEach { obj ->
                (obj["url"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let(this::add)
            }
        }.distinct()
        val isInteractiveTest = challengeId.isNotBlank() || specId.isNotBlank() ||
            type.contains("test", ignoreCase = true) ||
            typeName.contains("тест", ignoreCase = true) ||
            typeName.contains("цдз", ignoreCase = true)
        return CmsMaterialSummary(
            type = type,
            typeName = typeName,
            title = title,
            challengeId = challengeId,
            testSpecificationId = specId,
            candidateUrls = candidateUrls,
            isInteractiveTest = isInteractiveTest
        )
    }
}

data class CmsMaterialSummary(
    val type: String,
    val typeName: String,
    val title: String,
    val challengeId: String,
    val testSpecificationId: String,
    val candidateUrls: List<String>,
    val isInteractiveTest: Boolean
)
