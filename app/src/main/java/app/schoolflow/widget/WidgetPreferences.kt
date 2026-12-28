package app.schoolflow.widget

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.schoolflow.data.AppConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
internal data class SavedWidgetTheme(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val style: WidgetStyle,
    val favorite: Boolean = false
)

@Serializable
internal data class WidgetLibrary(
    val version: Int = 5,
    val default: WidgetStyle? = null,
    val instances: Map<Int, WidgetStyle> = emptyMap(),
    val byKind: Map<WidgetKind, WidgetStyle> = emptyMap(),
    val themes: List<SavedWidgetTheme> = emptyList(),
    val recent: List<Int> = emptyList(),
    val favorites: List<Int> = emptyList(),
    val legacyRead: Boolean = false
) {
    fun style(id: Int, kind: WidgetKind? = null) = instances[id] ?: byKind[kind] ?: default

    fun kind(kind: WidgetKind, style: WidgetStyle?) =
        copy(byKind = if (style == null) byKind - kind else byKind + (kind to style.checked())).record(style)

    fun migrate(config: AppConfig): WidgetLibrary {
        if (legacyRead) return this
        if (!config.widgetLight && config.widgetOpacity == 90) return copy(legacyRead = true)
        val preset = if (config.widgetLight) WidgetPreset.SNOW else WidgetPreset.AMOLED
        val alpha = mapOf(WidgetInk.BACKGROUND to config.widgetOpacity.coerceIn(0, 100))
        fun styled(base: WidgetStyle) = base.theme(preset).copy(opacity = alpha)
        val migratedKinds = WidgetKind.entries.associateWith { kind ->
            byKind[kind] ?: styled(WidgetStyle.forKind(kind))
        }
        return copy(default = default ?: styled(WidgetStyle()), byKind = migratedKinds, legacyRead = true)
    }

    fun apply(id: Int?, style: WidgetStyle?): WidgetLibrary {
        val changed = if (id == null) copy(default = style?.checked(), legacyRead = true)
            else copy(instances = if (style == null) instances - id else instances + (id to style.checked()))
        return changed.record(style)
    }

    private fun record(style: WidgetStyle?): WidgetLibrary {
        val colors = style?.let { it.colors.values.map(WidgetColor::argb) +
            it.typography.values.mapNotNull(TextStyle::color) + it.states.values.mapNotNull(StateStyle::color) }.orEmpty()
        return if (colors.isEmpty()) this else copy(recent = (colors + recent).distinct().take(16))
    }

    fun remap(old: IntArray, new: IntArray): WidgetLibrary {
        val pairs = old.zip(new).filter { (before, after) -> before > 0 && after > 0 && before != after }
        val copied = pairs.mapNotNull { (before, after) -> instances[before]?.let { after to it } }.toMap()
        return copy(instances = instances - pairs.map { it.first }.toSet() + copied)
    }

    fun saveTheme(name: String, style: WidgetStyle, id: String? = null): WidgetLibrary {
        val trimmed = name.trim().take(60)
        require(trimmed.isNotBlank())
        val index = themes.indexOfFirst { it.id == id }
        val changed = if (index >= 0) themes.toMutableList().apply { set(index, get(index).copy(name = trimmed, style = style.checked())) }
            else {
                require(themes.size < 50)
                themes + SavedWidgetTheme(name = trimmed, style = style.checked())
            }
        return copy(themes = changed)
    }

    fun copyTheme(theme: SavedWidgetTheme) =
        saveTheme("${theme.name.trim().take(52).trimEnd()} (копия)", theme.style)

    fun withColor(color: Int) = copy(recent = (listOf(color) + recent).distinct().take(16))
}

private val Context.styleStore by preferencesDataStore(
    "widget_visual_settings", corruptionHandler = androidx.datastore.core.handlers.ReplaceFileCorruptionHandler { emptyPreferences() }
)

@Singleton
class WidgetPreferences @Inject constructor(@param:ApplicationContext private val context: Context) {
    private val key = stringPreferencesKey("library")
    private val backupKey = stringPreferencesKey("previous_library")
    internal val data = context.styleStore.data.catch {
        if (it is IOException) emit(emptyPreferences()) else throw it
    }.map { preferences -> WidgetStyleFormat.library(preferences[key]) }.flowOn(Dispatchers.IO)

    internal val hasBackup = context.styleStore.data.catch {
        if (it is IOException) emit(emptyPreferences()) else throw it
    }.map { preferences -> !preferences[backupKey].isNullOrBlank() }.flowOn(Dispatchers.IO)

    internal suspend fun snapshot() = data.first()

    internal suspend fun saveBackup(previous: WidgetLibrary) {
        context.styleStore.edit { preferences ->
            preferences[backupKey] = WidgetStyleFormat.encodeLibrary(previous)
        }
    }

    internal suspend fun readBackup(): WidgetLibrary? {
        val raw = context.styleStore.data.catch {
            if (it is IOException) emit(emptyPreferences()) else throw it
        }.first()[backupKey] ?: return null
        return WidgetStyleFormat.library(raw)
    }

    internal suspend fun editWithBackup(previous: WidgetLibrary, transform: (WidgetLibrary) -> WidgetLibrary) {
        context.styleStore.edit { preferences ->
            val old = WidgetStyleFormat.library(preferences[key])
            val next = transform(old)
            if (next != old) {
                preferences[backupKey] = WidgetStyleFormat.encodeLibrary(previous)
                preferences[key] = WidgetStyleFormat.encodeLibrary(next)
            }
        }
    }

    internal suspend fun edit(transform: (WidgetLibrary) -> WidgetLibrary) {
        context.styleStore.edit { preferences ->
            val raw = preferences[key]
            val decoded = raw?.takeIf { it.length <= WidgetStyleFormat.MAX_STORE_LIMIT }?.let(WidgetStyleFormat::decodeLibrary)
            val old = decoded?.let(WidgetStyleFormat::sanitize) ?: WidgetLibrary()
            val next = transform(old)
            if (next != old || (decoded != null && decoded.version in 1..4)) {
                preferences[key] = WidgetStyleFormat.encodeLibrary(next)
            }
        }
    }

    internal suspend fun migrate(config: AppConfig, library: WidgetLibrary): WidgetLibrary {
        if (library.legacyRead) return library
        edit { it.migrate(config) }
        return snapshot()
    }
}

@Serializable
private data class ThemeFile(val version: Int, val name: String, val style: WidgetStyle)

internal object WidgetStyleFormat {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private const val THEME_LIMIT = 48 * 1024
    internal const val MAX_STORE_LIMIT = 1_048_576
    private const val STORE_LIMIT = MAX_STORE_LIMIT

    fun encodeLibrary(value: WidgetLibrary) = json.encodeToString(value).also { require(it.length <= STORE_LIMIT) }

    fun library(source: String?): WidgetLibrary {
        if (source == null || source.length > STORE_LIMIT) return WidgetLibrary()
        val decoded = decodeLibrary(source) ?: return WidgetLibrary()
        return sanitize(decoded)
    }

    internal fun decodeLibrary(source: String) = runCatching { json.decodeFromString<WidgetLibrary>(source) }.getOrNull()

    fun isLegacyLibrary(source: String?) = source?.takeIf { it.length <= STORE_LIMIT }?.let(::decodeLibrary)?.version?.let { it in 1..4 } == true

    fun sanitize(decoded: WidgetLibrary): WidgetLibrary {
        if (decoded.version !in 1..5) return WidgetLibrary()
        fun safe(style: WidgetStyle?) = style?.let {
            runCatching { upgraded(it, decoded.version).checked() }.getOrNull()
        }
        return decoded.copy(
            version = 5,
            default = safe(decoded.default),
            instances = decoded.instances.entries.mapNotNull { (id, style) ->
                if (id > 0) safe(style)?.let { id to it } else null
            }.toMap(),
            byKind = decoded.byKind.entries.mapNotNull { (kind, style) -> safe(style)?.let { kind to it } }.toMap(),
            themes = decoded.themes.take(50).filter { it.name.isNotBlank() && it.name.length <= 60 }
                .mapNotNull { theme -> safe(theme.style)?.let { theme.copy(style = it) } }.distinctBy { it.id },
            recent = decoded.recent.distinct().take(16), favorites = decoded.favorites.distinct().take(24)
        )
    }

    private fun upgraded(style: WidgetStyle, version: Int): WidgetStyle {
        style.checked()
        val current = if (version == 1) style.upgradedFrom151() else style
        val adapted = if (version < 3) current.upgradedForAdaptiveWidgets() else current
        val migratedGlow = if (version < 4 && !adapted.glow.enabled && adapted.glow.color == 0xFF76BAFF.toInt()) {
            adapted.copy(glow = adapted.glow.copy(color = 0xFF30D158.toInt(), colorSource = GlowColorSource.TEXT))
        } else adapted
        if (version >= 5) return migratedGlow
        val pillProgress = if (migratedGlow.progress.radius == 0 && migratedGlow.progress.height == 5) {
            migratedGlow.progress.copy(height = 2, radius = 14)
        } else migratedGlow.progress
        val resolvedGlow = if (migratedGlow.glow.enabled && !migratedGlow.glow.customMode &&
            GlowPreset.entries.none {
                it != GlowPreset.OFF && it != GlowPreset.CUSTOM &&
                    migratedGlow.glow.radius == it.radius &&
                    migratedGlow.glow.intensity == it.intensity &&
                    migratedGlow.glow.opacity == it.opacity
            }
        ) {
            migratedGlow.glow.copy(customMode = true)
        } else migratedGlow.glow
        return migratedGlow.copy(progress = pillProgress, glow = resolvedGlow)
    }

    fun encodeStyle(value: WidgetStyle) = json.encodeToString(value)
    fun style(source: String) = json.decodeFromString<WidgetStyle>(source).checked()
    fun export(theme: SavedWidgetTheme) = json.encodeToString(ThemeFile(5, theme.name, theme.style.checked()))

    fun import(input: InputStream): SavedWidgetTheme {
        val source = input.readNBytesCompat(THEME_LIMIT + 1)
        require(source.size <= THEME_LIMIT)
        val file = json.decodeFromString<ThemeFile>(source.toString(Charsets.UTF_8))
        require(file.version in 1..5 && file.name.trim().length in 1..60)
        return SavedWidgetTheme(name = file.name.trim(), style = upgraded(file.style, file.version).checked())
    }

    private fun InputStream.readNBytesCompat(limit: Int): ByteArray {
        val target = ByteArray(limit)
        var used = 0
        while (used < limit) {
            val read = read(target, used, limit - used)
            if (read <= 0) break
            used += read
        }
        return target.copyOf(used)
    }
}
