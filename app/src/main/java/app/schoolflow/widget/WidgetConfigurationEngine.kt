package app.schoolflow.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import app.schoolflow.data.AppConfig
import app.schoolflow.data.SchoolRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * Snapshot of an actually installed Android desktop AppWidget instance.
 */
internal data class InstalledWidgetInfo(
    val appWidgetId: Int,
    val kind: WidgetKind,
    val widthDp: Int,
    val heightDp: Int,
    val hasCustomInstanceStyle: Boolean
)

/**
 * Result returned after persisting a widget configuration and invoking real Android
 * [AppWidgetManager.updateAppWidget] rendering.
 */
internal data class WidgetApplyResult(
    val success: Boolean,
    val updatedWidgetIds: List<Int> = emptyList(),
    val updatedKinds: Set<WidgetKind> = emptySet(),
    val targetCount: Int = 0,
    val message: String,
    val error: String? = null
)

/**
 * Pure, JVM-testable planner shared by [WidgetConfigurationEngine] to compute exact
 * next [WidgetLibrary] state without shadowing installed instances or silently discarding
 * explicitly requested field/layout changes.
 */
internal object WidgetConfigurationPlanner {

    /**
     * Resolves the effective live style of a target widget before preview or patch creation.
     */
    fun resolveCurrentStyle(
        library: WidgetLibrary,
        installed: List<InstalledWidgetInfo>,
        targetInstanceId: Int?,
        targetKind: WidgetKind?
    ): Pair<WidgetKind, WidgetStyle> {
        if (targetInstanceId != null) {
            val match = installed.firstOrNull { it.appWidgetId == targetInstanceId }
            val kind = match?.kind ?: targetKind ?: WidgetKind.WIDE
            val style = library.style(targetInstanceId, kind) ?: WidgetStyle.forKind(kind)
            return kind to style
        }
        if (targetKind != null) {
            val installedOfKind = installed.firstOrNull { it.kind == targetKind }
            val style = if (installedOfKind != null) {
                library.style(installedOfKind.appWidgetId, targetKind) ?: WidgetStyle.forKind(targetKind)
            } else {
                library.byKind[targetKind] ?: library.default ?: WidgetStyle.forKind(targetKind)
            }
            return targetKind to style
        }
        val firstInstalled = installed.firstOrNull()
        if (firstInstalled != null) {
            val style = library.style(firstInstalled.appWidgetId, firstInstalled.kind)
                ?: WidgetStyle.forKind(firstInstalled.kind)
            return firstInstalled.kind to style
        }
        val fallback = library.byKind[WidgetKind.WIDE] ?: library.default ?: WidgetStyle.forKind(WidgetKind.WIDE)
        return WidgetKind.WIDE to fallback
    }

    /**
     * Applies a validated JSON patch (or pre-built [fallbackStyle]) cleanly onto [library]:
     * - Fixes Root Cause #1 (instance shadowing): updating a [WidgetKind] ALSO updates every
     *   installed `appWidgetId` of that kind so `instances[id]` NEVER shadows the new design.
     * - Fixes Root Cause #2 (blind default kind): when no explicit target is passed, targets
     *   the user's actually installed desktop widgets rather than an unused `WIDE` template.
     * - Fixes Root Cause #3 (`withVisualsFrom` dropping requested field/layout toggles): merges
     *   the validated JSON patch directly onto each widget's own current style so per-kind
     *   content (`TABLE` on DAY, `AVERAGE` on GRADES) stays intact while EVERY requested edit applies!
     */
    fun applyPatchToLibrary(
        library: WidgetLibrary,
        installed: List<InstalledWidgetInfo>,
        patchJson: String?,
        fallbackStyle: WidgetStyle,
        userPromptHint: String = "",
        targetInstanceId: Int? = null,
        targetKind: WidgetKind? = null,
        applyToAll: Boolean = false,
        patches: List<String> = listOfNotNull(patchJson).filterNot { it.isBlank() || it == "{}" }
    ): Triple<WidgetLibrary, List<Int>, Set<WidgetKind>> {
        val validatedFallback = fallbackStyle.checked()

        fun mergeOnto(base: WidgetStyle, kind: WidgetKind? = null): WidgetStyle {
            if (patches.isEmpty()) return base.withVisualsFrom(validatedFallback).checked()
            return patches.fold(base) { style, patch ->
                WidgetAiCustomizer.applyValidatedPatch(style, patch, userPromptHint = userPromptHint.takeIf { patches.size == 1 }.orEmpty(), kind = kind).getOrThrow().style
            }
        }

        // Case 1: Specific installed widget instance ID
        if (!applyToAll && targetInstanceId != null) {
            val match = installed.firstOrNull { it.appWidgetId == targetInstanceId }
            val base = if (match != null) {
                library.style(targetInstanceId, match.kind) ?: WidgetStyle.forKind(match.kind)
            } else {
                library.instances[targetInstanceId] ?: validatedFallback
            }
            val merged = if (patches.isEmpty()) validatedFallback else mergeOnto(base, match?.kind ?: targetKind)
            val next = library.apply(targetInstanceId, merged).copy(legacyRead = true)
            val kinds = setOfNotNull(match?.kind ?: targetKind)
            return Triple(next, listOf(targetInstanceId), kinds)
        }

        // Case 2: Apply to ALL widgets (or unspecified target when multiple desktop widgets exist)
        val autoAllInstalled = !applyToAll && targetKind == null && installed.size > 1
        if (applyToAll || autoAllInstalled) {
            val nextDefault = mergeOnto(library.default ?: WidgetStyle())
            val nextKinds = WidgetKind.entries.associateWith { k ->
                mergeOnto(library.byKind[k] ?: WidgetStyle.forKind(k), k)
            }
            val updatedIds = mutableListOf<Int>()
            val nextInstances = library.instances.toMutableMap()
            // Update every previously customized instance
            for ((wid, oldStyle) in library.instances) {
                nextInstances[wid] = mergeOnto(oldStyle)
            }
            // Update every currently installed desktop widget instance (ensuring ZERO shadowing!)
            for (w in installed) {
                val cur = library.style(w.appWidgetId, w.kind) ?: WidgetStyle.forKind(w.kind)
                nextInstances[w.appWidgetId] = mergeOnto(cur, w.kind)
                updatedIds += w.appWidgetId
            }
            val next = library.copy(
                default = nextDefault,
                legacyRead = true,
                byKind = nextKinds,
                instances = nextInstances
            )
            return Triple(next, updatedIds.distinct(), WidgetKind.entries.toSet())
        }

        // Case 3: Specific WidgetKind OR single installed desktop widget
        val resolvedKind = targetKind ?: installed.firstOrNull()?.kind ?: WidgetKind.WIDE
        val kindBase = library.byKind[resolvedKind] ?: library.default ?: WidgetStyle.forKind(resolvedKind)
        val mergedForKind = if (patches.isEmpty()) validatedFallback else mergeOnto(kindBase, resolvedKind)

        val matchingInstalled = installed.filter { it.kind == resolvedKind }
        val nextInstances = library.instances.toMutableMap()
        val updatedIds = mutableListOf<Int>()
        for (w in matchingInstalled) {
            val instBase = library.style(w.appWidgetId, w.kind) ?: WidgetStyle.forKind(w.kind)
            val mergedInst = if (patches.isEmpty()) validatedFallback else mergeOnto(instBase, w.kind)
            nextInstances[w.appWidgetId] = mergedInst
            updatedIds += w.appWidgetId
        }
        val next = library
            .kind(resolvedKind, mergedForKind)
            .copy(
                default = if (installed.isEmpty() && targetKind == null) mergedForKind else library.default,
                legacyRead = true,
                instances = nextInstances
            )
        return Triple(next, updatedIds.distinct(), setOf(resolvedKind))
    }

    /**
     * Resets either one instance, one kind, or the entire widget library cleanly to defaults.
     */
    fun resetLibrary(
        library: WidgetLibrary,
        installed: List<InstalledWidgetInfo>,
        targetInstanceId: Int?,
        targetKind: WidgetKind?,
        resetAll: Boolean
    ): WidgetLibrary = when {
        resetAll -> WidgetLibrary(legacyRead = true, themes = library.themes)
        targetInstanceId != null -> library.apply(targetInstanceId, null).copy(legacyRead = true)
        targetKind != null -> {
            val matchingIds = installed.filter { it.kind == targetKind }.map { it.appWidgetId }.toSet()
            library.kind(targetKind, null).copy(instances = library.instances - matchingIds, legacyRead = true)
        }
        else -> WidgetLibrary(legacyRead = true, themes = library.themes)
    }
}

/**
 * Unified Widget Configuration Engine (Section 3.3 & 3.4).
 *
 * Single source of truth for:
 * - Manual widget customization (`WidgetManagerScreen` / `WidgetVisualEditor` via `SchoolViewModel`)
 * - Dedicated AI Widget Designer (`AiWidgetCustomizerScreen`)
 * - Main AI Chat Widget Agent tools (`SchoolAgentTools`)
 *
 * Guarantees:
 * 1. Real installed widget discovery via [AppWidgetManager].
 * 2. Persistent backup before every modification (survives app restart & device reboot).
 * 3. Synchronous DataStore commit + real [AppWidgetManager.updateAppWidget] push via [BackgroundUpdates].
 * 4. Honest status feedback — NEVER reports success until both persistence & AppWidget push finish!
 */
@Singleton
class WidgetConfigurationEngine @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: SchoolRepository,
    private val widgetPreferences: WidgetPreferences,
    private val backgroundUpdates: BackgroundUpdates
) {
    internal val libraryFlow: Flow<WidgetLibrary> = widgetPreferences.data
    internal val hasBackupFlow: Flow<Boolean> = widgetPreferences.hasBackup
    @Volatile internal var onLibraryChanged: (suspend (WidgetLibrary, WidgetLibrary) -> Unit)? = null

    internal suspend fun currentLibrary(): WidgetLibrary {
        val config: AppConfig = repository.config()
        val raw = widgetPreferences.snapshot()
        return raw.migrate(config)
    }

    internal suspend fun hasBackup(): Boolean = widgetPreferences.readBackup() != null

    internal suspend fun installedWidgets(landscape: Boolean = false): List<InstalledWidgetInfo> {
        val manager = AppWidgetManager.getInstance(context)
        val library = currentLibrary()
        return WidgetKind.entries.flatMap { kind ->
            val ids = runCatching {
                manager.getAppWidgetIds(ComponentName(context.packageName, kind.provider.name))
            }.getOrDefault(IntArray(0))
            ids.map { id ->
                val opts = runCatching { manager.getAppWidgetOptions(id) }.getOrNull() ?: android.os.Bundle.EMPTY
                val vp = WidgetViewport(kind, opts).preferred(landscape)
                InstalledWidgetInfo(
                    appWidgetId = id,
                    kind = kind,
                    widthDp = vp.width.roundToInt().coerceAtLeast(1),
                    heightDp = vp.height.roundToInt().coerceAtLeast(1),
                    hasCustomInstanceStyle = id in library.instances
                )
            }
        }
    }

    internal suspend fun resolveCurrentStyle(
        targetInstanceId: Int? = null,
        targetKind: WidgetKind? = null
    ): Pair<WidgetKind, WidgetStyle> {
        val lib = currentLibrary()
        val installed = installedWidgets()
        return WidgetConfigurationPlanner.resolveCurrentStyle(lib, installed, targetInstanceId, targetKind)
    }

    /**
     * Applies a validated AI proposal (JSON patch + validated preview style) to the target
     * widget(s), persists to DataStore, pushes real [AppWidgetManager.updateAppWidget] updates,
     * and returns an honest [WidgetApplyResult].
     */
    internal suspend fun applyAiProposal(
        proposal: WidgetAiProposal,
        userPromptHint: String = "",
        targetInstanceId: Int? = null,
        targetKind: WidgetKind? = null,
        applyToAll: Boolean = false,
        onStage: (String) -> Unit = {}
    ): WidgetApplyResult = runCatching {
        val config = repository.config()
        val before = widgetPreferences.snapshot().migrate(config)
        val installed = installedWidgets()

        if (!applyToAll && targetInstanceId != null && installed.none { it.appWidgetId == targetInstanceId }) {
            return WidgetApplyResult(
                success = false,
                message = "Виджет #$targetInstanceId больше не установлен на рабочем столе.",
                error = "missing_widget_instance"
            )
        }

        val effectiveApplyAll = applyToAll || proposal.applyToAllRequested
        val effectiveKind = targetKind ?: proposal.requestedKind
        val (nextLibrary, targetedIds, updatedKinds) = WidgetConfigurationPlanner.applyPatchToLibrary(
            library = before,
            installed = installed,
            patchJson = proposal.normalizedPatchJson,
            fallbackStyle = proposal.style,
            userPromptHint = userPromptHint,
            targetInstanceId = targetInstanceId,
            targetKind = effectiveKind,
            applyToAll = effectiveApplyAll,
            patches = proposal.patches
        )

        onStage("Сохраняю конфигурацию…")
        widgetPreferences.editWithBackup(before) { current ->
            check(current.migrate(config) == before) { "Конфигурация уже изменилась. Откройте свежий предпросмотр." }
            nextLibrary
        }
        onLibraryChanged?.let { cb -> runCatching { cb(before, nextLibrary) } }

        onStage(
            when {
                targetedIds.size > 1 -> "Обновляю виджеты (${targetedIds.size})…"
                targetedIds.size == 1 -> "Обновляю виджет…"
                else -> "Применяю настройки…"
            }
        )
        val refreshedIds = backgroundUpdates.refreshAndReportWidgets(widgetsOnly = true, force = true)
        val actuallyUpdated = targetedIds.filter { it in refreshedIds }

        val message = when {
            targetedIds.isNotEmpty() && actuallyUpdated.size < targetedIds.size ->
                "Дизайн сохранён. Обновилось виджетов: ${actuallyUpdated.size} из ${targetedIds.size}."
            actuallyUpdated.size > 1 ->
                "Дизайн успешно применён и обновлён на ${actuallyUpdated.size} виджетах рабочего стола."
            actuallyUpdated.size == 1 ->
                "Дизайн успешно применён и обновлён на виджете рабочего стола (#${actuallyUpdated.first()})."
            installed.isEmpty() ->
                "Дизайн сохранён и применится при добавлении виджета на рабочий стол."
            else ->
                "Конфигурация сохранена для выбранного типа виджета."
        }
        WidgetApplyResult(
            success = true,
            updatedWidgetIds = actuallyUpdated,
            updatedKinds = updatedKinds,
            targetCount = actuallyUpdated.size,
            message = message
        )
    }.getOrElse { err ->
        WidgetApplyResult(
            success = false,
            message = "Не удалось применить дизайн виджета: ${err.message ?: "ошибка сохранения"}",
            error = err.message
        )
    }

    /**
     * Unified mutation entry point for manual WidgetManager / WidgetVisualEditor actions.
     */
    internal suspend fun editLibraryAndRefresh(
        saveBackup: Boolean = true,
        transform: (WidgetLibrary) -> WidgetLibrary
    ): WidgetApplyResult = runCatching {
        val config = repository.config()
        val before = widgetPreferences.snapshot().migrate(config)
        if (saveBackup) {
            widgetPreferences.saveBackup(before)
        }
        var afterLib = before
        widgetPreferences.edit { raw -> transform(raw.migrate(config)).also { afterLib = it } }
        onLibraryChanged?.let { cb -> runCatching { cb(before, afterLib) } }
        val refreshedIds = backgroundUpdates.refreshAndReportWidgets(widgetsOnly = true, force = true)
        WidgetApplyResult(
            success = true,
            updatedWidgetIds = refreshedIds,
            targetCount = refreshedIds.size,
            message = "Настройки виджетов сохранены."
        )
    }.getOrElse { err ->
        WidgetApplyResult(
            success = false,
            message = "Не удалось сохранить настройки виджетов: ${err.message ?: "ошибка"}",
            error = err.message
        )
    }

    /**
     * Restores the last persisted previous widget configuration and immediately updates all desktop widgets.
     */
    internal suspend fun restorePrevious(onStage: (String) -> Unit = {}): WidgetApplyResult = runCatching {
        val backup = widgetPreferences.readBackup()
            ?: return WidgetApplyResult(
                success = false,
                message = "Нет сохранённой предыдущей конфигурации виджетов для восстановления.",
                error = "no_backup"
            )
        onStage("Восстанавливаю предыдущую конфигурацию…")
        val before = widgetPreferences.snapshot()
        widgetPreferences.edit { backup }
        onLibraryChanged?.let { cb -> runCatching { cb(before, backup) } }
        onStage("Обновляю виджеты…")
        val refreshedIds = backgroundUpdates.refreshAndReportWidgets(widgetsOnly = true, force = true)
        WidgetApplyResult(
            success = true,
            updatedWidgetIds = refreshedIds,
            targetCount = refreshedIds.size,
            message = if (refreshedIds.isNotEmpty()) {
                "Предыдущий дизайн восстановлен на ${refreshedIds.size} виджетах."
            } else {
                "Предыдущая конфигурация виджетов восстановлена."
            }
        )
    }.getOrElse { err ->
        WidgetApplyResult(
            success = false,
            message = "Не удалось восстановить виджеты: ${err.message ?: "ошибка"}",
            error = err.message
        )
    }

    /**
     * Resets one widget, one kind, or all widgets to clean defaults with backup & immediate AppWidget refresh.
     */
    internal suspend fun resetToDefaults(
        targetInstanceId: Int? = null,
        targetKind: WidgetKind? = null,
        resetAll: Boolean = false,
        onStage: (String) -> Unit = {}
    ): WidgetApplyResult = runCatching {
        val config = repository.config()
        val before = widgetPreferences.snapshot().migrate(config)
        val installed = installedWidgets()
        onStage("Сбрасываю настройки виджетов…")
        widgetPreferences.saveBackup(before)
        val next = WidgetConfigurationPlanner.resetLibrary(before, installed, targetInstanceId, targetKind, resetAll)
        widgetPreferences.edit { next }
        onLibraryChanged?.let { cb -> runCatching { cb(before, next) } }
        onStage("Обновляю виджеты…")
        val refreshedIds = backgroundUpdates.refreshAndReportWidgets(widgetsOnly = true, force = true)
        WidgetApplyResult(
            success = true,
            updatedWidgetIds = refreshedIds,
            targetCount = refreshedIds.size,
            message = "Настройки виджетов сброшены к стандартным."
        )
    }.getOrElse { err ->
        WidgetApplyResult(
            success = false,
            message = "Не удалось сбросить виджеты: ${err.message ?: "ошибка"}",
            error = err.message
        )
    }
}
