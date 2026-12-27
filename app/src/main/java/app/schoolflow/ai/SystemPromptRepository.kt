package app.schoolflow.ai

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Loads individual per-profile system prompts from `assets/ai_prompts/<profile_id>.txt`.
 * Each profile has its own dedicated file so visual persona, explanation structure,
 * and honesty guidelines are cleanly versioned and verifiable.
 */
@Singleton
class SystemPromptRepository @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val cache = ConcurrentHashMap<String, String>()

    fun promptFor(profile: AiProfileSpec): String {
        cache[profile.id]?.let { return it }
        val loaded = runCatching {
            context.assets.open(profile.promptAssetPath).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
        }.getOrNull()
        val resolved = loaded?.takeIf { it.isNotBlank() } ?: fallbackPrompt(profile)
        cache[profile.id] = resolved
        return resolved
    }

    companion object {
        fun loadFromAssetsDir(assetsRoot: File, profile: AiProfileSpec): String {
            val file = File(assetsRoot, profile.promptAssetPath)
            require(file.isFile) { "Missing prompt asset file: ${file.absolutePath}" }
            return file.readText(Charsets.UTF_8).trim()
        }

        private fun fallbackPrompt(profile: AiProfileSpec): String =
            "Ролевой профиль School Flow AI 1.0: ${profile.displayName}. " +
                "${profile.description} Стиль: ${profile.generation.responseStyle}. " +
                "Структура: ${profile.generation.explanationStructure}. " +
                "При прямом вопросе о фактической вычислительной модели отвечай достоверно."
    }
}
