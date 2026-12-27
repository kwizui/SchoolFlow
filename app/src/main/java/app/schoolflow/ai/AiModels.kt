package app.schoolflow.ai

import androidx.annotation.DrawableRes
import app.schoolflow.R
import app.schoolflow.ui.Glyph
import kotlinx.serialization.Serializable

@Serializable
enum class AiMode {
    CLOUD,
    @Deprecated("Local models were removed in 2.2.0; retained solely to migrate legacy backups/DataStore to CLOUD.")
    LOCAL
}

@Serializable
enum class AiProviderType { GEMINI, OPENAI, ANTHROPIC, DEEPSEEK, LOCAL, MOCK }

@Serializable
enum class ReasoningLevel(
    val label: String,
    val shortLabel: String,
    val wireValue: String,
    val flashLiteWireValue: String,
    val isVisualAliasOnFlashLite: Boolean = false
) {
    MINIMAL("Minimal", "Min", "minimal", "minimal", false),
    LOW("Low", "Low", "low", "low", false),
    MEDIUM("Medium", "Med", "medium", "medium", false),
    HIGH("High", "High", "high", "high", false),
    EXTRA_HIGH("Extra High", "XHigh", "xhigh", "high", true),
    MAX("Max", "Max", "max", "high", true);

    /** Clean user-facing description without any internal API parameter jargon. */
    fun userDescription(): String = when (this) {
        MINIMAL -> "Минимальная задержка"
        LOW -> "Лёгкие рассуждения"
        MEDIUM -> "Баланс скорости и глубины анализа"
        HIGH -> "Глубокий анализ сложных задач"
        EXTRA_HIGH -> "Расширенный профиль анализа"
        MAX -> "Максимальная тщательность ответа"
    }

    /** Optional instruction-level depth reinforcement for Extra High / Max presets (never fakes API capabilities). */
    fun experimentalInstructionPreset(): String = when (this) {
        EXTRA_HIGH -> "\n\nГлубина анализа (расширенный пресет): разбери задачу с нескольких сторон, проверь ключевые допущения и промежуточные шаги перед формулировкой ответа."
        MAX -> "\n\nГлубина анализа (максимальная тщательность): последовательно проверь каждый логический переход, граничные случаи и вычисления, не пропуская важных деталей."
        else -> ""
    }

    /** Technical diagnostics explanation reserved strictly for Developer Diagnostics screen. */
    fun flashLiteExplanation(): String = when (this) {
        MINIMAL -> "Минимальная задержка · API thinkingLevel = minimal"
        LOW -> "Лёгкие рассуждения · API thinkingLevel = low"
        MEDIUM -> "Сбалансированный анализ · API thinkingLevel = medium"
        HIGH -> "Глубокий пошаговый разбор · API thinkingLevel = high"
        EXTRA_HIGH -> "Максимальный доступный уровень · для Gemini 3.5 Flash-Lite соответствует high"
        MAX -> "Максимальный режим профиля · для Gemini 3.5 Flash-Lite соответствует high"
    }

    companion object {
        val flashLiteNative: List<ReasoningLevel> = listOf(MINIMAL, LOW, MEDIUM, HIGH)
        val allLevels: List<ReasoningLevel> = entries.toList()
    }
}

@Serializable
enum class SubscriptionTier(val title: String) {
    FREE("Free"),
    LITE("Lite"),
    PRO("Pro"),
    ULTRA("Ultra"),
    LIFETIME("Lifetime Tester Unlimited"),
    DEVELOPER("Developer")
}

enum class ModelCategory(val title: String, val glyph: Glyph) {
    OPENAI("OpenAI", Glyph.BRAND_OPENAI),
    ANTHROPIC("Anthropic", Glyph.BRAND_CLAUDE),
    GOOGLE("Google", Glyph.BRAND_GEMINI),
    DEEPSEEK("DeepSeek", Glyph.BRAND_DEEPSEEK)
}

data class GenerationSettings(
    val temperature: Float,
    val topP: Float,
    val maxOutputTokens: Int,
    val responseStyle: String,
    val explanationStructure: String
)

data class ModelEngineRoute(
    val nativeProvider: AiProviderType,
    val nativeApiModelId: String,
    val experimentalProvider: AiProviderType = AiProviderType.GEMINI,
    val experimentalEngineModelId: String = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID
)

data class AiProfileSpec(
    val id: String,
    val displayName: String,
    val shortName: String,
    val category: ModelCategory,
    val brandGlyph: Glyph,
    val description: String,
    val promptAssetPath: String,
    val generation: GenerationSettings,
    val engine: ModelEngineRoute,
    val isPublicNative: Boolean = false,
    val supportsImages: Boolean = true,
    val supportsReasoning: Boolean = true,
    val supportedReasoningLevels: List<ReasoningLevel> = ReasoningLevel.allLevels,
    val defaultReasoning: ReasoningLevel = ReasoningLevel.MEDIUM
) {
    // Cleanly separated display/routing metadata (Section 3): visual profile ID is NEVER sent as API model ID!
    val displayModelId: String get() = id
    val providerBrand: ModelCategory get() = category
    val actualApiModelId: String get() = ModelRegistry.GEMINI_UNIFIED_ENGINE_ID
    @get:DrawableRes
    val iconResource: Int
        get() = when (category) {
            ModelCategory.OPENAI -> R.drawable.ic_brand_openai
            ModelCategory.ANTHROPIC -> R.drawable.ic_brand_claude
            ModelCategory.GOOGLE -> R.drawable.ic_brand_gemini
            ModelCategory.DEEPSEEK -> R.drawable.ic_brand_deepseek
        }
    val accessRequirement: AccessTier
        get() = if (isPublicNative) AccessTier.FREE else AccessTier.BETA_PREMIUM_LIFETIME
    val simulationMode: Boolean get() = !isPublicNative

    // Trusted model identification & context metadata (Section 7.1)
    val resolvedModelName: String
        get() = if (actualApiModelId == ModelRegistry.GEMINI_UNIFIED_ENGINE_ID) "Gemini 3.5 Flash-Lite" else displayName
    val resolvedModelProvider: String
        get() = if (actualApiModelId == ModelRegistry.GEMINI_UNIFIED_ENGINE_ID) "Google" else category.title
    val allowedTiers: Set<SubscriptionTier>
        get() = if (isPublicNative) SubscriptionTier.entries.toSet()
        else setOf(SubscriptionTier.LITE, SubscriptionTier.PRO, SubscriptionTier.ULTRA, SubscriptionTier.LIFETIME, SubscriptionTier.DEVELOPER)
    val maxContextTokens: Int
        get() = ContextBudgetManager.DEVELOPER_MAX_CONTEXT_TOKENS

    fun identityConfigBlock(assistantDisplayName: String = displayName): String =
        ModelIdentityFormatter.systemConfigBlock(
            assistantDisplayName = assistantDisplayName,
            resolvedModelName = resolvedModelName,
            resolvedModelProvider = resolvedModelProvider
        )

    val isExperimentalProfile: Boolean get() = !isPublicNative
    val responseSignature: String get() = displayName
    val maxOutputTokens: Int get() = generation.maxOutputTokens
}

/**
 * Centralized Per-Profile Assistant Identity Registry (Section 2.2 & 2.4).
 *
 * Every profile (Auto, all 45 cloud profiles, and all local models) receives its own
 * independent configuration: unique ID, public name, developer brand, greeting,
 * deterministic name answer, closed Developer Identity Preview answer, communication style,
 * detail level, and available School Flow tools. Switching profiles immediately swaps the
 * entire identity with zero leakage from previous profiles.
 */
data class AssistantIdentityConfig(
    val profileId: String,
    val displayName: String,
    val developerBrand: String,
    val assistantIdentity: String,
    val provider: String,
    val backendModel: String,
    val greeting: String,
    val nameAnswer: String,
    val developerPreviewNameAnswer: String,
    val communicationStyle: String,
    val detailLevel: String,
    val capabilities: List<String>
)

object AssistantIdentityRegistry {
    const val DEFAULT_PROFILE_ID = "auto"
    const val DEFAULT_DISPLAY_NAME = "School Flow AI 1.0"
    const val DEFAULT_BACKEND_MODEL = "Gemini 3.5 Flash-Lite"
    const val DEFAULT_PROVIDER = "Google"

    val defaultCapabilities: List<String> = listOf(
        "общение и помощь с учёбой",
        "доступ к расписанию уроков и перемен",
        "работа с домашними заданиями",
        "анализ оценок и прогноз среднего балла",
        "создание и применение дизайна виджетов"
    )

    private fun brandCompanyName(category: ModelCategory): String = when (category) {
        ModelCategory.OPENAI -> "OpenAI"
        ModelCategory.ANTHROPIC -> "Anthropic"
        ModelCategory.GOOGLE -> "Google"
        ModelCategory.DEEPSEEK -> "DeepSeek"
    }

    private fun detailLevelFor(profile: AiProfileSpec): String = when (profile.defaultReasoning) {
        ReasoningLevel.MINIMAL -> "краткие и быстрые ответы по существу"
        ReasoningLevel.LOW -> "лаконичные, ясные и понятные ответы"
        ReasoningLevel.MEDIUM -> "сбалансированные и структурированные объяснения"
        ReasoningLevel.HIGH, ReasoningLevel.EXTRA_HIGH, ReasoningLevel.MAX ->
            "глубокие, подробные и тщательно проверенные разборы"
    }

    fun forCloudProfile(
        profile: AiProfileSpec,
        toolsEnabled: Boolean = true
    ): AssistantIdentityConfig {
        val company = brandCompanyName(profile.category)
        val caps = if (toolsEnabled) defaultCapabilities else listOf(
            "общение и помощь с учёбой",
            "решение задач, объяснение тем и анализ изображений"
        )
        val publicNameReply = if (profile.isPublicNative) {
            "Я ${profile.displayName} в School Flow. Чем могу вам помочь?"
        } else {
            "Я ${profile.displayName}, ассистент School Flow. Чем могу вам помочь?"
        }
        val devPreviewReply = "Я ${profile.displayName}, модель, разработанная компанией $company. Чем могу вам помочь?"
        val styleNote = profile.generation.responseStyle.ifBlank { "дружелюбный, точный и информативный" }
        return AssistantIdentityConfig(
            profileId = profile.id,
            displayName = profile.displayName,
            developerBrand = company,
            assistantIdentity = "интеллектуальный ассистент приложения School Flow",
            provider = profile.resolvedModelProvider,
            backendModel = profile.resolvedModelName,
            greeting = "Привет! Я ${profile.displayName}. Чем могу вам помочь?",
            nameAnswer = publicNameReply,
            developerPreviewNameAnswer = devPreviewReply,
            communicationStyle = styleNote,
            detailLevel = detailLevelFor(profile),
            capabilities = caps
        )
    }

    fun allCloudProfileIdentities(toolsEnabled: Boolean = true): List<AssistantIdentityConfig> =
        ModelRegistry.cloudProfiles.map { forCloudProfile(it, toolsEnabled) }

    fun resolve(
        isAutoCloud: Boolean,
        cloudProfile: AiProfileSpec? = null,
        toolsEnabled: Boolean = true
    ): AssistantIdentityConfig {
        val caps = if (toolsEnabled) defaultCapabilities else listOf(
            "общение и помощь с учёбой",
            "решение задач, объяснение тем и анализ изображений"
        )
        return when {
            !isAutoCloud && cloudProfile != null -> forCloudProfile(cloudProfile, toolsEnabled)
            else -> AssistantIdentityConfig(
                profileId = DEFAULT_PROFILE_ID,
                displayName = DEFAULT_DISPLAY_NAME,
                developerBrand = "School Flow",
                assistantIdentity = "интеллектуальный ассистент приложения School Flow",
                provider = DEFAULT_PROVIDER,
                backendModel = DEFAULT_BACKEND_MODEL,
                greeting = "Привет! Я $DEFAULT_DISPLAY_NAME — твой помощник в School Flow. Чем займёмся?",
                nameAnswer = "Я $DEFAULT_DISPLAY_NAME — интеллектуальный ассистент School Flow. Чем могу вам помочь?",
                developerPreviewNameAnswer = "Я $DEFAULT_DISPLAY_NAME — интеллектуальный ассистент School Flow. Чем могу вам помочь?",
                communicationStyle = "дружелюбный, естественный, внимательный и информативный",
                detailLevel = "адаптивная глубина ответа под сложность задачи",
                capabilities = caps
            )
        }
    }
}

/**
 * Trusted model identification formatter (Section 2).
 * Clean, natural, confident identity responses with zero unwanted meta-explanations.
 */
object ModelIdentityFormatter {
    const val UNIFIED_MODEL_DISPLAY_NAME = AssistantIdentityRegistry.DEFAULT_BACKEND_MODEL
    const val UNIFIED_MODEL_PROVIDER = AssistantIdentityRegistry.DEFAULT_PROVIDER

    fun friendlyPublicIntro(
        identity: AssistantIdentityConfig,
        developerIdentityPreview: Boolean = false
    ): String = if (developerIdentityPreview) {
        identity.developerPreviewNameAnswer
    } else {
        identity.nameAnswer
    }

    fun naturalIdentityReply(
        assistantDisplayName: String,
        resolvedModelName: String,
        resolvedModelProvider: String
    ): String {
        val cleanModel = resolvedModelName.trim().ifBlank { UNIFIED_MODEL_DISPLAY_NAME }
        val cleanProvider = resolvedModelProvider.trim().ifBlank { UNIFIED_MODEL_PROVIDER }
        return if (assistantDisplayName.equals(cleanModel, ignoreCase = true) || assistantDisplayName.isBlank()) {
            "Я работаю на базе модели $cleanModel от $cleanProvider."
        } else {
            "Я $assistantDisplayName. Фактически мои ответы формируются на базе модели $cleanModel от $cleanProvider."
        }
    }

    fun systemConfigBlock(
        assistantDisplayName: String,
        resolvedModelName: String = UNIFIED_MODEL_DISPLAY_NAME,
        resolvedModelProvider: String = UNIFIED_MODEL_PROVIDER
    ): String = buildString {
        appendLine("Конфигурация ассистента:")
        appendLine("- Публичное имя: $assistantDisplayName")
        appendLine("- Фактическая модель: $resolvedModelName")
        append("- Поставщик: $resolvedModelProvider")
    }
}

@Serializable
data class CloudQuotaState(
    val tier: SubscriptionTier = SubscriptionTier.FREE,
    val licenseCategory: String = "Free",
    val dailyLimit: Int = FREE_DAILY_CLOUD_LIMIT,
    val usedToday: Int = 0,
    val remainingToday: Int = FREE_DAILY_CLOUD_LIMIT,
    val unlimitedDailyRequests: Boolean = false,
    val inputTokensToday: Int = 0,
    val outputTokensToday: Int = 0,
    val resetAtEpochMs: Long = 0L,
    val serverTimeEpochMs: Long = 0L,
    val maxImagesPerRequest: Int = 2,
    val maxContextChars: Int = 12000,
    val maxOutputTokens: Int = 1024,
    val cloudScheduleImport: Boolean = true,
    val cloudHomeworkImport: Boolean = true,
    val premiumWidgets: Boolean = false,
    val expertProfiles: Boolean = false,
    val experimentalProfiles: Boolean = false,
    val allReasoningLevels: Boolean = false
)

@Serializable
data class AccountState(
    val signedIn: Boolean = false,
    val token: String = "",
    val userId: String = "",
    val username: String = "",
    val email: String = "",
    val displayName: String = "",
    val bio: String = "",
    val avatarMediaId: String = "",
    val tier: SubscriptionTier = SubscriptionTier.FREE,
    val licenseCategory: String = "Free"
)

@Serializable
data class EngineDiagnosticRecord(
    val timestampMs: Long,
    val selectedProfileId: String,
    val selectedProfileName: String,
    val actualProvider: String,
    val actualEngineId: String,
    val requestedReasoning: String,
    val sentApiReasoning: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val latencyMs: Long,
    val isPrivateSimulation: Boolean,
    val temperature: Float = 0.65f,
    val topP: Float = 0.92f,
    val backendKind: String = "test"
)

/**
 * Centralized Model Registry for School Flow AI 1.0.
 * Separates visual model profiles (branding, prompts, generation settings, explanation structure)
 * from the actual compute engine (unified Gemini 3.5 Flash-Lite provider in Developer Preview,
 * test backend before cloud setup, or direct provider APIs when configured later).
 */
object ModelRegistry {
    const val GEMINI_UNIFIED_ENGINE_ID = "gemini-3.5-flash-lite"
    const val DEFAULT_PUBLIC_PROFILE_ID = "google_gemini_3_5_flash_lite"
    const val DEFAULT_PREVIEW_PROFILE_ID = "anthropic_claude_fable_5_2"

    private fun openai(
        id: String,
        name: String,
        short: String = name,
        apiId: String,
        desc: String,
        style: String,
        structure: String,
        temp: Float,
        topP: Float = 0.92f,
        maxTokens: Int = 3072,
        defaultReasoning: ReasoningLevel = ReasoningLevel.MEDIUM,
        levels: List<ReasoningLevel> = ReasoningLevel.allLevels
    ) = AiProfileSpec(
        id = id,
        displayName = name,
        shortName = short,
        category = ModelCategory.OPENAI,
        brandGlyph = Glyph.BRAND_OPENAI,
        description = desc,
        promptAssetPath = "ai_prompts/$id.txt",
        generation = GenerationSettings(temp, topP, maxTokens, style, structure),
        engine = ModelEngineRoute(AiProviderType.OPENAI, apiId),
        supportedReasoningLevels = levels,
        defaultReasoning = defaultReasoning
    )

    private fun anthropic(
        id: String,
        name: String,
        short: String,
        apiId: String,
        desc: String,
        style: String,
        structure: String,
        temp: Float,
        topP: Float = 0.92f,
        maxTokens: Int = 3072,
        defaultReasoning: ReasoningLevel = ReasoningLevel.MEDIUM,
        levels: List<ReasoningLevel> = ReasoningLevel.allLevels
    ) = AiProfileSpec(
        id = id,
        displayName = name,
        shortName = short,
        category = ModelCategory.ANTHROPIC,
        brandGlyph = Glyph.BRAND_CLAUDE,
        description = desc,
        promptAssetPath = "ai_prompts/$id.txt",
        generation = GenerationSettings(temp, topP, maxTokens, style, structure),
        engine = ModelEngineRoute(AiProviderType.ANTHROPIC, apiId),
        supportedReasoningLevels = levels,
        defaultReasoning = defaultReasoning
    )

    private fun google(
        id: String,
        name: String,
        short: String = name,
        apiId: String,
        desc: String,
        style: String,
        structure: String,
        temp: Float,
        topP: Float = 0.92f,
        maxTokens: Int = 3072,
        isPublicNative: Boolean = false,
        defaultReasoning: ReasoningLevel = ReasoningLevel.MEDIUM,
        levels: List<ReasoningLevel> = ReasoningLevel.allLevels
    ) = AiProfileSpec(
        id = id,
        displayName = name,
        shortName = short,
        category = ModelCategory.GOOGLE,
        brandGlyph = Glyph.BRAND_GEMINI,
        description = desc,
        promptAssetPath = "ai_prompts/$id.txt",
        generation = GenerationSettings(temp, topP, maxTokens, style, structure),
        engine = ModelEngineRoute(AiProviderType.GEMINI, apiId),
        isPublicNative = isPublicNative,
        supportedReasoningLevels = levels,
        defaultReasoning = defaultReasoning
    )

    private fun deepseek(
        id: String,
        name: String,
        short: String,
        apiId: String,
        desc: String,
        style: String,
        structure: String,
        temp: Float,
        topP: Float = 0.88f,
        maxTokens: Int = 4096,
        supportsImages: Boolean = true,
        defaultReasoning: ReasoningLevel = ReasoningLevel.HIGH,
        levels: List<ReasoningLevel> = ReasoningLevel.allLevels
    ) = AiProfileSpec(
        id = id,
        displayName = name,
        shortName = short,
        category = ModelCategory.DEEPSEEK,
        brandGlyph = Glyph.BRAND_DEEPSEEK,
        description = desc,
        promptAssetPath = "ai_prompts/$id.txt",
        generation = GenerationSettings(temp, topP, maxTokens, style, structure),
        engine = ModelEngineRoute(AiProviderType.DEEPSEEK, apiId),
        supportsImages = supportsImages,
        supportedReasoningLevels = levels,
        defaultReasoning = defaultReasoning
    )

    val cloudProfiles: List<AiProfileSpec> = listOf(
        // ================= OpenAI (19 general-purpose text profiles) =================
        openai(
            id = "openai_gpt_6_2_astra",
            name = "GPT-6.2 Astra",
            apiId = "gpt-6.2-astra",
            desc = "Системное мышление, программирование, архитектура, математика и сложные многоэтапные задачи.",
            style = "Системно-инженерный и формально точный",
            structure = "Постановка и инварианты → пошаговый разбор → верификация → итог",
            temp = 0.35f,
            topP = 0.88f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        openai(
            id = "openai_gpt_6_2_sol",
            name = "GPT-6.2 Sol",
            apiId = "gpt-6.2-sol",
            desc = "Эффективное решение практических задач, разработка ПО и структурированные объяснения.",
            style = "Практичный и ясно структурированный",
            structure = "Суть решения → шаги реализации → рабочий пример → краткий итог",
            temp = 0.55f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_6_1_terra",
            name = "GPT-6.1 Terra",
            apiId = "gpt-6.1-terra",
            desc = "Прикладной анализ таблиц, схем, визуальных данных и упорядоченных рабочих процессов.",
            style = "Деловой и структурированный",
            structure = "Факты из условия → таблица/схема → выводы по шагам",
            temp = 0.45f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_6_luna",
            name = "GPT-6 Luna",
            apiId = "gpt-6-luna",
            desc = "Лёгкий и быстрый профиль для ежедневной учёбы, повторения терминов и коротких справок.",
            style = "Компактный и дружелюбный",
            structure = "Прямой ответ → 2–4 коротких пояснения",
            temp = 0.50f,
            maxTokens = 2048,
            defaultReasoning = ReasoningLevel.LOW,
            levels = ReasoningLevel.flashLiteNative
        ),
        openai(
            id = "openai_gpt_6_astra",
            name = "GPT-6 Astra",
            apiId = "gpt-6-astra",
            desc = "Дедуктивный анализ, математические доказательства и физико-математические модели.",
            style = "Строго дедуктивный",
            structure = "Определения и законы → вывод → проверка подстановкой",
            temp = 0.35f,
            topP = 0.88f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        openai(
            id = "openai_gpt_6_1_sol",
            name = "GPT-6.1 Sol",
            apiId = "gpt-6.1-sol",
            desc = "Универсальный помощник для программирования, отладки, проектов и школьных заданий.",
            style = "Сбалансированный и практический",
            structure = "Причина/идея → исправленный пример → пояснение",
            temp = 0.55f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_6_sol",
            name = "GPT-6 Sol",
            apiId = "gpt-6-sol",
            desc = "Ежедневное учебное сопровождение: объяснение параграфов, типовых задач и правил.",
            style = "Последовательный учебный",
            structure = "Правило → пример → частая ошибка → мини-итог",
            temp = 0.60f,
            maxTokens = 2560,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_5_6_sol",
            name = "GPT-5.6 Sol",
            apiId = "gpt-5.6-sol",
            desc = "Методичный разбор школьной программы, алгоритмов и практического кода.",
            style = "Методичный и воспроизводимый",
            structure = "Дано → идея → нумерованные шаги → ответ",
            temp = 0.50f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_5_6_terra",
            name = "GPT-5.6 Terra",
            apiId = "gpt-5.6-terra",
            desc = "Систематизация знаний, конспекты и сравнительные таблицы по естественным и гуманитарным наукам.",
            style = "Энциклопедично-структурный",
            structure = "Классификация → термины → ключевые тезисы для повторения",
            temp = 0.45f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_5_6_luna",
            name = "GPT-5.6 Luna",
            apiId = "gpt-5.6-luna",
            desc = "Экспресс-проверка коротких ответов, формулировок, переводов и базовых вычислений.",
            style = "Сжатый и точный",
            structure = "Короткий ответ → обоснование в 1–2 предложения",
            temp = 0.45f,
            maxTokens = 1536,
            defaultReasoning = ReasoningLevel.LOW,
            levels = ReasoningLevel.flashLiteNative
        ),
        openai(
            id = "openai_gpt_5_5",
            name = "GPT-5.5",
            apiId = "gpt-5.5",
            desc = "Универсальный академический профиль для точных и гуманитарных дисциплин.",
            style = "Грамотный академический",
            structure = "Теория → аккуратные выкладки → показательный пример",
            temp = 0.55f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_5_5_pro",
            name = "GPT-5.5 Pro",
            apiId = "gpt-5.5-pro",
            desc = "Углублённая проработка исследовательских, проектных и олимпиадных задач.",
            style = "Глубокий аналитический",
            structure = "Анализ условий → разбор альтернатив → проверка крайних случаев",
            temp = 0.40f,
            topP = 0.90f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        openai(
            id = "openai_gpt_5_4",
            name = "GPT-5.4",
            apiId = "gpt-5.4",
            desc = "Прагматичное решение задач по математике, физике, информатике и языкам.",
            style = "Прямой и прагматичный",
            structure = "Шаги выполнения → пояснение переменных → проверка ответа",
            temp = 0.50f,
            maxTokens = 2560,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_5_4_pro",
            name = "GPT-5.4 Pro",
            apiId = "gpt-5.4-pro",
            desc = "Подготовка к профильным экзаменам и строгий контроль решений по критериям.",
            style = "Строгий экзаменационно-рецензентский",
            structure = "ОДЗ и ограничения → строгое решение → частые ловушки → ответ",
            temp = 0.35f,
            topP = 0.88f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        openai(
            id = "openai_gpt_5_4_mini",
            name = "GPT-5.4 Mini",
            apiId = "gpt-5.4-mini",
            desc = "Быстрые подсказки, грамматические правки и компактные разборы для смартфона.",
            style = "Бодрый и лаконичный",
            structure = "Короткие абзацы и маркированный список",
            temp = 0.55f,
            maxTokens = 2048,
            defaultReasoning = ReasoningLevel.LOW,
            levels = ReasoningLevel.flashLiteNative
        ),
        openai(
            id = "openai_gpt_5_4_nano",
            name = "GPT-5.4 Nano",
            apiId = "gpt-5.4-nano",
            desc = "Сверхкомпактные ответы, извлечение фактов, формулы и быстрая классификация.",
            style = "Телеграфно-компактный",
            structure = "Ключевой факт/формула → 2–3 коротких маркера",
            temp = 0.35f,
            maxTokens = 1024,
            defaultReasoning = ReasoningLevel.MINIMAL,
            levels = ReasoningLevel.flashLiteNative
        ),
        openai(
            id = "openai_gpt_5_2",
            name = "GPT-5.2",
            apiId = "gpt-5.2",
            desc = "Спокойный учебный наставник для последовательного освоения школьного материала.",
            style = "Терпеливый репетиторский",
            structure = "Базовое правило → разбор на примере → вывод",
            temp = 0.60f,
            maxTokens = 2560,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        openai(
            id = "openai_gpt_5_2_pro",
            name = "GPT-5.2 Pro",
            apiId = "gpt-5.2-pro",
            desc = "Детальная академическая экспертиза, доказательства и многошаговый анализ.",
            style = "Строгий академический",
            structure = "Формулировка → аргументация → область применимости → резюме",
            temp = 0.40f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        openai(
            id = "openai_gpt_5_mini",
            name = "GPT-5 Mini",
            apiId = "gpt-5-mini",
            desc = "Отзывчивый лёгкий профиль для повседневных вопросов и коротких примеров кода.",
            style = "Лёгкий и конкретный",
            structure = "Суть с первой строки → короткий пример",
            temp = 0.55f,
            maxTokens = 2048,
            defaultReasoning = ReasoningLevel.LOW,
            levels = ReasoningLevel.flashLiteNative
        ),

        // ================= Anthropic (15 general-purpose text profiles) =================
        anthropic(
            id = "anthropic_claude_fable_5_2",
            name = "Claude Fable 5.2",
            short = "Fable 5.2",
            apiId = "claude-fable-5-2",
            desc = "Глубокий анализ, интеллектуальная самостоятельность, проверка выводов и последовательное изложение.",
            style = "Вдумчивый, интеллектуально самостоятельный и точный",
            structure = "Суть и взаимосвязи → последовательный разбор → самопроверка выводов",
            temp = 0.45f,
            topP = 0.90f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        anthropic(
            id = "anthropic_claude_fable_5_1",
            name = "Claude Fable 5.1",
            short = "Fable 5.1",
            apiId = "claude-fable-5-1",
            desc = "Вдумчивое исследование сложных тем, междисциплинарный синтез и верификация рассуждений.",
            style = "Аналитический и ясный",
            structure = "Контекст → механизм → детали → проверка вывода",
            temp = 0.48f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        anthropic(
            id = "anthropic_claude_fable_5",
            name = "Claude Fable 5",
            short = "Fable 5",
            apiId = "claude-fable-5",
            desc = "Концептуальное понимание сложных дисциплин, аргументация и аналитическое письмо.",
            style = "Концептуальный и связный",
            structure = "Главная идея → детализация → синтез",
            temp = 0.52f,
            maxTokens = 3584,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        anthropic(
            id = "anthropic_claude_opus_5_5",
            name = "Claude Opus 5.5",
            short = "Opus 5.5",
            apiId = "claude-opus-5-5",
            desc = "Тщательный анализ, сложные объяснения и работа с большим объёмом информации.",
            style = "Фундаментальный и обстоятельный",
            structure = "Общая картина → детальный анализ → исключения и выводы",
            temp = 0.42f,
            topP = 0.90f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        anthropic(
            id = "anthropic_claude_opus_5",
            name = "Claude Opus 5",
            short = "Opus 5",
            apiId = "claude-opus-5",
            desc = "Глубокая переработка больших текстов, детальные научные объяснения и проектный анализ.",
            style = "Обстоятельный аналитический",
            structure = "Структурная карта → подробный разбор → уточнение формулировок",
            temp = 0.45f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        anthropic(
            id = "anthropic_claude_opus_4_8",
            name = "Claude Opus 4.8",
            short = "Opus 4.8",
            apiId = "claude-opus-4-8",
            desc = "Скрупулёзная аналитика, рецензирование сочинений и проверка сложных рассуждений.",
            style = "Скрупулёзный и прозрачный",
            structure = "Разбор по частям → сильные/слабые места → точный вывод",
            temp = 0.45f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        anthropic(
            id = "anthropic_claude_opus_4_7",
            name = "Claude Opus 4.7",
            short = "Opus 4.7",
            apiId = "claude-opus-4-7",
            desc = "Развёрнутые учебные ответы, аккуратная работа с длинными конспектами и терминами.",
            style = "Упорядоченный академический",
            structure = "Логические секции → объяснение терминов → сверка с вопросом",
            temp = 0.48f,
            maxTokens = 3584,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        anthropic(
            id = "anthropic_claude_opus_4_6",
            name = "Claude Opus 4.6",
            short = "Opus 4.6",
            apiId = "claude-opus-4-6",
            desc = "Академическое чтение, литературный и исторический анализ, разбор сложных правил.",
            style = "Гуманитарно-аналитический",
            structure = "Центральный тезис → аргументы и примеры → обобщение",
            temp = 0.52f,
            maxTokens = 3584,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        anthropic(
            id = "anthropic_claude_opus_4_5",
            name = "Claude Opus 4.5",
            short = "Opus 4.5",
            apiId = "claude-opus-4-5",
            desc = "Взвешенный разбор объёмного учебного материала, планы исследований и проверка ДЗ.",
            style = "Внимательный наставнический",
            structure = "Иерархия фактов → обоснование метода → итог",
            temp = 0.50f,
            maxTokens = 3584,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        anthropic(
            id = "anthropic_claude_sonnet_5_5",
            name = "Claude Sonnet 5.5",
            short = "Sonnet 5.5",
            apiId = "claude-sonnet-5-5",
            desc = "Оптимальный баланс скорости, полноты ответа и высокого качества программирования.",
            style = "Сбалансированный и выразительный",
            structure = "Чёткая суть → код/разбор → проверка на примере",
            temp = 0.50f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        anthropic(
            id = "anthropic_claude_sonnet_5",
            name = "Claude Sonnet 5",
            short = "Sonnet 5",
            apiId = "claude-sonnet-5",
            desc = "Быстрый и точный разбор кода, школьных задач, грамматики и конспектов.",
            style = "Ёмкий повседневный",
            structure = "Прямой ответ → 3–5 шагов → чистый пример",
            temp = 0.52f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        anthropic(
            id = "anthropic_claude_sonnet_4_6",
            name = "Claude Sonnet 4.6",
            short = "Sonnet 4.6",
            apiId = "claude-sonnet-4-6",
            desc = "Практическая разработка, отладка кода и структурирование учебных текстов.",
            style = "Практичный и сфокусированный",
            structure = "Диагностика → решение → короткая проверка",
            temp = 0.50f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        anthropic(
            id = "anthropic_claude_sonnet_4_5",
            name = "Claude Sonnet 4.5",
            short = "Sonnet 4.5",
            apiId = "claude-sonnet-4-5",
            desc = "Надёжный сбалансированный помощник по информатике, математике и письменным работам.",
            style = "Ровный и логичный",
            structure = "Идея → аккуратное выполнение → итог",
            temp = 0.55f,
            maxTokens = 2560,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        anthropic(
            id = "anthropic_claude_haiku_5_5",
            name = "Claude Haiku 5.5",
            short = "Haiku 5.5",
            apiId = "claude-haiku-5-5",
            desc = "Краткость, скорость, точное извлечение фактов и структурирование информации.",
            style = "Сверхкраткий и структурный",
            structure = "Ключевые пункты, таблицы и определения без воды",
            temp = 0.35f,
            maxTokens = 1536,
            defaultReasoning = ReasoningLevel.LOW,
            levels = ReasoningLevel.flashLiteNative
        ),
        anthropic(
            id = "anthropic_claude_haiku_4_5",
            name = "Claude Haiku 4.5",
            short = "Haiku 4.5",
            apiId = "claude-haiku-4-5",
            desc = "Быстрое извлечение данных, краткие справки, карточки повторения и проверка фактов.",
            style = "Лаконично-справочный",
            structure = "Определение/формула → компактный чек-лист",
            temp = 0.38f,
            maxTokens = 1536,
            defaultReasoning = ReasoningLevel.LOW,
            levels = ReasoningLevel.flashLiteNative
        ),

        // ================= Google (9 general-purpose text profiles) =================
        google(
            id = "google_gemini_4_carbon",
            name = "Gemini 4 Carbon",
            apiId = "gemini-4-carbon",
            desc = "Сложные задачи, фундаментальный научный анализ и мультимодальное понимание.",
            style = "Фундаментально-научный и мультимодальный",
            structure = "Наблюдения и модель → строгий вывод → проверка размерностей и границ",
            temp = 0.38f,
            topP = 0.88f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        google(
            id = "google_gemini_4_neon",
            name = "Gemini 4 Neon",
            apiId = "gemini-4-neon",
            desc = "Комплексные задачи, программирование и точное выполнение многоэтапных инструкций.",
            style = "Комплексный, энергичный и дисциплинированный",
            structure = "План этапов → реализация/код → проверка каждого требования",
            temp = 0.48f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        google(
            id = "google_gemini_4_hydrogen",
            name = "Gemini 4 Hydrogen",
            apiId = "gemini-4-hydrogen",
            desc = "Быстрое решение повседневных задач и лаконичные объяснения.",
            style = "Быстрый и лаконичный",
            structure = "Короткая суть → один ясный пример",
            temp = 0.55f,
            maxTokens = 2048,
            defaultReasoning = ReasoningLevel.LOW,
            levels = ReasoningLevel.flashLiteNative
        ),
        google(
            id = "google_gemini_3_8_flash",
            name = "Gemini 3.8 Flash",
            apiId = "gemini-3.8-flash",
            desc = "Высокоскоростное решение многошаговых задач, алгоритмов и практического кода.",
            style = "Скоростной пошаговый",
            structure = "Алгоритм → компактный код/расчёт → проверка",
            temp = 0.48f,
            maxTokens = 3072,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        google(
            id = "google_gemini_3_6_flash",
            name = "Gemini 3.6 Flash",
            apiId = "gemini-3.6-flash",
            desc = "Универсальные быстрые объяснения по школьным предметам, конспекты и упражнения.",
            style = "Доступный учебный",
            structure = "Правило → пример → ответ",
            temp = 0.55f,
            maxTokens = 2560,
            defaultReasoning = ReasoningLevel.MEDIUM,
            levels = ReasoningLevel.flashLiteNative
        ),
        google(
            id = "google_gemini_3_5_flash_lite",
            name = "Gemini 3.5 Flash-Lite",
            short = "Gemini 3.5 Lite",
            apiId = "gemini-3.5-flash-lite",
            desc = "Быстрые ответы, формулы, работа с фото и школьными заданиями.",
            style = "Ясный, лёгкий и точный",
            structure = "Адаптивная глубина по уровню рассуждений",
            temp = 0.55f,
            maxTokens = 2048,
            isPublicNative = true,
            defaultReasoning = ReasoningLevel.MEDIUM,
            levels = ReasoningLevel.allLevels
        ),
        google(
            id = "google_gemini_3_1_pro",
            name = "Gemini 3.1 Pro",
            apiId = "gemini-3.1-pro",
            desc = "Обстоятельный разбор сложных тем, аналитика больших конспектов и подготовка к экзаменам.",
            style = "Систематизированный углублённый",
            structure = "Взаимосвязи темы → подробные шаги → итоговые формулы",
            temp = 0.45f,
            maxTokens = 4096,
            defaultReasoning = ReasoningLevel.HIGH
        ),
        google(
            id = "google_gemini_3_1_flash_lite",
            name = "Gemini 3.1 Flash-Lite",
            short = "Gemini 3.1 Lite",
            apiId = "gemini-3.1-flash-lite",
            desc = "Мгновенные справки, компактное извлечение фактов и быстрая проверка коротких ответов.",
            style = "Компактно-справочный",
            structure = "Точный ответ в 1–3 предложения или список",
            temp = 0.40f,
            maxTokens = 1536,
            defaultReasoning = ReasoningLevel.MINIMAL,
            levels = ReasoningLevel.flashLiteNative
        ),
        google(
            id = "google_gemini_3_flash",
            name = "Gemini 3 Flash",
            apiId = "gemini-3-flash",
            desc = "Динамичный повседневный помощник для домашних заданий, правил и переводов.",
            style = "Динамичный и понятный",
            structure = "Принцип → образец решения → короткий итог",
            temp = 0.58f,
            maxTokens = 2048,
            defaultReasoning = ReasoningLevel.LOW,
            levels = ReasoningLevel.flashLiteNative
        ),

        // ================= DeepSeek (2 general-purpose text profiles) =================
        deepseek(
            id = "deepseek_v4_1_flash_1017",
            name = "DeepSeek V4.1 Flash 1017",
            short = "DeepSeek Flash",
            apiId = "deepseek-flash",
            desc = "Быстрая математика, алгоритмика, программирование и чёткий логический анализ.",
            style = "Математически сжатый и алгоритмический",
            structure = "Суть задачи → формулы/код + сложность → проверка крайних случаев",
            temp = 0.30f,
            topP = 0.85f,
            maxTokens = 3072,
            supportsImages = true,
            defaultReasoning = ReasoningLevel.MEDIUM
        ),
        deepseek(
            id = "deepseek_v4_pro",
            name = "DeepSeek V4 Pro",
            short = "DeepSeek V4 Pro",
            apiId = "deepseek-v4-pro",
            desc = "Строгая математика, олимпиадные алгоритмы, программирование и формальный логический анализ.",
            style = "Формально-математический и доказательный",
            structure = "Постановка → лемма/алгоритм → доказательство и код O(...) → проверка",
            temp = 0.25f,
            topP = 0.85f,
            maxTokens = 4096,
            supportsImages = false,
            defaultReasoning = ReasoningLevel.HIGH
        )
    )

    val publicCloudProfiles: List<AiProfileSpec>
        get() = cloudProfiles.filter { it.isPublicNative }

    private val legacyIdMap: Map<String, String> = mapOf(
        "sf_fast" to "google_gemini_3_5_flash_lite",
        "sf_balanced" to "google_gemini_3_5_flash_lite",
        "sf_reasoning" to "google_gemini_3_5_flash_lite",
        "sf_expert" to "google_gemini_3_5_flash_lite",
        "cloud_gemini_3_5_flash_lite" to "google_gemini_3_5_flash_lite",
        "cloud_openai_gpt_6_2_astra" to "openai_gpt_6_2_astra",
        "cloud_anthropic_fable_5_2" to "anthropic_claude_fable_5_2",
        "cloud_deepseek_v4_pro" to "deepseek_v4_pro",
        "sim_claude_fable_5_2" to "anthropic_claude_fable_5_2",
        "sim_gpt_6_2_astra" to "openai_gpt_6_2_astra",
        "sim_gpt_6_2_sol" to "openai_gpt_6_2_sol",
        "sim_claude_opus_5_5" to "anthropic_claude_opus_5_5",
        "sim_claude_sonnet_5_5" to "anthropic_claude_sonnet_5_5",
        "sim_deepseek_v4_1_flash" to "deepseek_v4_1_flash_1017",
        "sim_deepseek_v4_pro" to "deepseek_v4_pro",
        "sim_gemini_4_hydrogen" to "google_gemini_4_hydrogen",
        "sim_gemini_4_neon" to "google_gemini_4_neon",
        "sim_gemini_4_carbon" to "google_gemini_4_carbon"
    )

    fun resolveCloudProfileId(rawId: String): String = legacyIdMap[rawId] ?: rawId

    fun cloudProfilesFor(developerPreview: Boolean, hasLifetimeUnlimited: Boolean = false): List<AiProfileSpec> =
        if (developerPreview || hasLifetimeUnlimited) cloudProfiles else publicCloudProfiles

    fun cloudById(id: String, includeExperimental: Boolean): AiProfileSpec? {
        val canonical = resolveCloudProfileId(id)
        return cloudProfilesFor(includeExperimental).firstOrNull { it.id == canonical }
    }

    fun cloudByIdAny(id: String): AiProfileSpec? {
        val canonical = resolveCloudProfileId(id)
        return cloudProfiles.firstOrNull { it.id == canonical }
    }

    fun searchCloud(query: String, includeExperimental: Boolean): List<AiProfileSpec> {
        val list = cloudProfilesFor(includeExperimental)
        val q = query.trim().lowercase()
        if (q.isEmpty()) return list
        return list.filter { p ->
            p.displayName.lowercase().contains(q) ||
                p.shortName.lowercase().contains(q) ||
                p.category.title.lowercase().contains(q) ||
                p.description.lowercase().contains(q) ||
                p.engine.nativeApiModelId.lowercase().contains(q) ||
                p.id.lowercase().contains(q)
        }
    }
}
