package app.schoolflow.data

import java.util.Locale

object SubjectCatalog {
    const val DEFAULT_ICON = "book"
    const val LEGACY_COLOR_COUNT = 8
    private val spaces = Regex("\\s+")
    private val searchSeparators = Regex("[^\\p{L}\\p{N}]+")

    enum class Category { MATH, LANGUAGES, SCIENCES, SOCIETY, ARTS, CUSTOM }

    data class Preset(
        val id: String, val name: String, val shortName: String, val category: Category,
        val color: Int, val aliases: List<String>, val popular: Boolean = false
    ) {
        val icon get() = "subject_$id"
        internal val searchKeys = (listOf(name, shortName) + aliases).map(SubjectCatalog::normalize).toSet()
    }

    private data class LegacyStyle(val name: String, val color: Int, val icon: String, val aliases: List<String>)
    data class Style(val color: Int, val icon: String)

    val builtIn = listOf(
        Preset("math", "Математика", "Мат.", Category.MATH, 8, listOf("матеша", "матем", "мат", "math", "mathematics"), popular = true),
        Preset("algebra", "Алгебра", "Алг.", Category.MATH, 9, listOf("алг", "алгебр"), popular = true),
        Preset("geometry", "Геометрия", "Геом.", Category.MATH, 10, listOf("геом"), popular = true),
        Preset("statistics", "Вероятность и статистика", "Вер. и стат.", Category.MATH, 11, listOf("вероятность", "статистика", "верстат", "вис")),
        Preset("computing", "Информатика", "Инф.", Category.MATH, 12, listOf("инфа", "инф", "икт", "информ", "инф и икт", "информатика и икт", "computing"), popular = true),
        Preset("russian", "Русский язык", "Рус.", Category.LANGUAGES, 13, listOf("рус", "русский", "рус яз", "рус яз.", "рус язык", "русский яз"), popular = true),
        Preset("english", "Английский язык", "Англ.", Category.LANGUAGES, 14, listOf("англ", "английский", "англ яз", "англ язык", "английский яз", "ин яз", "иностр яз", "иностранный язык", "english"), popular = true),
        Preset("german", "Немецкий язык", "Нем.", Category.LANGUAGES, 15, listOf("нем", "немецкий", "нем яз", "нем язык", "de")),
        Preset("french", "Французский язык", "Франц.", Category.LANGUAGES, 16, listOf("франц", "французский", "фр", "фр яз", "франц яз", "франц язык", "fr")),
        Preset("spanish", "Испанский язык", "Исп.", Category.LANGUAGES, 17, listOf("исп", "испанский", "исп яз", "исп язык", "es")),
        Preset("chinese", "Китайский язык", "Кит.", Category.LANGUAGES, 18, listOf("кит", "китайский", "кит яз", "кит язык", "中文")),
        Preset("native_language", "Родной язык", "Род. яз.", Category.LANGUAGES, 19, listOf("родной", "род яз", "родн яз")),
        Preset("chuvash", "Чувашский язык", "Чуваш.", Category.LANGUAGES, 20, listOf("чуваш", "чувашский", "чув яз")),
        Preset("tatar", "Татарский язык", "Тат.", Category.LANGUAGES, 21, listOf("тат", "татарский", "тат яз")),
        Preset("literature", "Литература", "Лит.", Category.LANGUAGES, 22, listOf("литра", "лит ра", "лит"), popular = true),
        Preset("native_literature", "Родная литература", "Род. лит.", Category.LANGUAGES, 23, listOf("род лит", "род литра", "родн лит")),
        Preset("reading", "Литературное чтение", "Лит. чт.", Category.LANGUAGES, 24, listOf("чтение", "лит чт", "лит чтение")),
        Preset("physics", "Физика", "Физ.", Category.SCIENCES, 25, listOf("физ", "physics"), popular = true),
        Preset("chemistry", "Химия", "Хим.", Category.SCIENCES, 26, listOf("хим", "chemistry"), popular = true),
        Preset("biology", "Биология", "Биол.", Category.SCIENCES, 27, listOf("биол", "био", "biology"), popular = true),
        Preset("geography", "География", "Геогр.", Category.SCIENCES, 28, listOf("геогр", "гео"), popular = true),
        Preset("astronomy", "Астрономия", "Астр.", Category.SCIENCES, 29, listOf("астр", "астро")),
        Preset("world_studies", "Окружающий мир", "Окр. мир", Category.SCIENCES, 30, listOf("окр мир", "окружающий", "окружайка")),
        Preset("ecology", "Экология", "Экол.", Category.SCIENCES, 31, listOf("экол")),
        Preset("natural_science", "Естествознание", "Естеств.", Category.SCIENCES, 32, listOf("естеств", "естественные науки")),
        Preset("history", "История", "Ист.", Category.SOCIETY, 33, listOf("ист", "history"), popular = true),
        Preset("russian_history", "История России", "Ист. России", Category.SOCIETY, 34, listOf("ист рос", "ист россии", "российская история")),
        Preset("world_history", "Всеобщая история", "Всеобщ. ист.", Category.SOCIETY, 35, listOf("всеобщ ист", "всемирная история", "всеобщая")),
        Preset("social_studies", "Обществознание", "Обществ.", Category.SOCIETY, 36, listOf("общага", "общ", "обществ", "общество", "обществозн"), popular = true),
        Preset("economics", "Экономика", "Экон.", Category.SOCIETY, 37, listOf("экон")),
        Preset("law", "Право", "Право", Category.SOCIETY, 38, listOf("правоведение", "юр")),
        Preset("financial_literacy", "Финансовая грамотность", "Финграм.", Category.SOCIETY, 39, listOf("финграм", "фин грамотность", "финансы")),
        Preset("local_studies", "Краеведение", "Краевед.", Category.SOCIETY, 40, listOf("краевед", "край")),
        Preset("music", "Музыка", "Муз.", Category.ARTS, 41, listOf("муз")),
        Preset("art", "ИЗО", "ИЗО", Category.ARTS, 42, listOf("рисование", "изобразительное искусство")),
        Preset("culture", "МХК", "МХК", Category.ARTS, 43, listOf("мировая художественная культура", "художественная культура")),
        Preset("drafting", "Черчение", "Черч.", Category.ARTS, 44, listOf("черч")),
        Preset("technology", "Технология", "Техн.", Category.ARTS, 45, listOf("техн")),
        Preset("craft", "Труд", "Труд", Category.ARTS, 46, listOf("труды", "трудовое обучение")),
        Preset("physical_education", "Физкультура", "Физра", Category.ARTS, 47, listOf("физра", "физ ра", "физ культура", "физическая культура", "фк"), popular = true),
        Preset("life_safety", "ОБЖ", "ОБЖ", Category.ARTS, 48, listOf("основы безопасности жизнедеятельности")),
        Preset("defence", "ОБЗР", "ОБЗР", Category.ARTS, 49, listOf("основы безопасности и защиты родины", "безопасность и защита родины")),
        Preset("robotics", "Робототехника", "Робототех.", Category.ARTS, 50, listOf("роботы", "робот")),
        Preset("project", "Индивидуальный проект", "Инд. проект", Category.ARTS, 51, listOf("инд проект", "индивидуальный", "ип")),
        Preset("important_talks", "Разговоры о важном", "Разговоры", Category.ARTS, 52, listOf("ров", "разговоры", "важное")),
        Preset("class_hour", "Классный час", "Кл. час", Category.ARTS, 53, listOf("кл час", "классный", "класс час")),
    )

    // Preserve stored palette indices, then append the catalog defaults.
    val palette = listOf(
        0xFF0A84FF.toInt(), 0xFFFF6B6B.toInt(), 0xFFBF5AF2.toInt(), 0xFF64D2FF.toInt(),
        0xFFFFD60A.toInt(), 0xFFFF9F0A.toInt(), 0xFF30D158.toInt(), 0xFFFF375F.toInt(),
        0xFF72A7FF.toInt(), 0xFF0A84FF.toInt(), 0xFFBA92FF.toInt(), 0xFF918CFF.toInt(),
        0xFF909AFF.toInt(), 0xFFFF676C.toInt(), 0xFFFFA04C.toInt(), 0xFFFFCA67.toInt(),
        0xFF699BFF.toInt(), 0xFFFF7962.toInt(), 0xFFFF547F.toInt(), 0xFFDCA5FC.toInt(),
        0xFFFF846B.toInt(), 0xFF79C8A4.toInt(), 0xFFFF86BF.toInt(), 0xFFE98EE8.toInt(),
        0xFFDC9DF9.toInt(), 0xFF64D2FF.toInt(), 0xFF4EDDD1.toInt(), 0xFF8BDC70.toInt(),
        0xFF3ADEA0.toInt(), 0xFFB0A3FF.toInt(), 0xFF6CC8ED.toInt(), 0xFF6ED887.toInt(),
        0xFFA4D780.toInt(), 0xFFFFC356.toInt(), 0xFFF3A875.toInt(), 0xFFD7A77B.toInt(),
        0xFFCBB1FF.toInt(), 0xFF6FB7E6.toInt(), 0xFFFFDA8C.toInt(), 0xFF4FCBB9.toInt(),
        0xFFE9A57C.toInt(), 0xFFF994DE.toInt(), 0xFFF9A460.toInt(), 0xFFD190FF.toInt(),
        0xFF87C4FF.toInt(), 0xFF93B6CD.toInt(), 0xFFE4AB68.toInt(), 0xFF30D158.toInt(),
        0xFFFF7C87.toInt(), 0xFFADC875.toInt(), 0xFF55D5F9.toInt(), 0xFF75CCDF.toInt(),
        0xFFE998AA.toInt(), 0xFF89CFAF.toInt()
    )

    val popular = builtIn.filter { it.popular }
    private val byId = builtIn.associateBy { it.id }
    private val byName = builtIn.associateBy { normalize(it.name) }
    private val byAlias = builtIn.flatMap { entry -> entry.searchKeys.map { it to entry } }
        .groupBy({ it.first }, { it.second })
    private val legacy: List<LegacyStyle> = listOf(
        LegacyStyle("Математика", 0, "math", listOf("алгебра", "геометрия", "math", "mathematics")),
        LegacyStyle("Русский язык", 1, "language", listOf("русский", "русский язык")),
        LegacyStyle("Литература", 2, "book", listOf("литература", "чтение")),
        LegacyStyle("Английский язык", 3, "language", listOf("английский", "английский язык", "english")),
        LegacyStyle("История", 4, "clock", listOf("история")),
        LegacyStyle("Обществознание", 5, "book", listOf("обществознание", "общество")),
        LegacyStyle("География", 6, "globe", listOf("география")),
        LegacyStyle("Биология", 7, "leaf", listOf("биология")),
        LegacyStyle("Физика", 0, "atom", listOf("физика")),
        LegacyStyle("Химия", 3, "flask", listOf("химия")),
        LegacyStyle("Информатика", 0, "code", listOf("информатика", "икт")),
        LegacyStyle("Физическая культура", 6, "sport", listOf("физическая культура", "физкультура", "физра", "фк")),
        LegacyStyle("Музыка", 7, "music", listOf("музыка")),
        LegacyStyle("Изобразительное искусство", 5, "art", listOf("изобразительное искусство", "изо", "рисование")),
        LegacyStyle("Технология", 4, "tools", listOf("технология", "труд")),
        LegacyStyle("ОБЖ", 1, "shield", listOf("обж", "основы безопасности жизнедеятельности"))
    )


    private val legacyKeys = legacy.flatMap { entry ->
        (listOf(entry.name) + entry.aliases).map { it.trim().lowercase(Locale.ROOT) to entry }
    }.toMap()
    val icons = builtIn.mapTo(mutableSetOf()) { it.icon } + legacy.map { it.icon } + DEFAULT_ICON

    fun nameKey(value: String) = value.trim().lowercase(Locale.ROOT).replace(spaces, " ")

    fun normalize(value: String) = nameKey(value).replace('ё', 'е')
        .replace(searchSeparators, " ").trim()

    fun presetFor(name: String): Preset? {
        val key = normalize(name)
        return byName[key] ?: byAlias[key]?.singleOrNull()
    }

    fun byId(id: String?) = byId[id]

    fun styleFor(name: String): Style = presetFor(name)?.let { Style(it.color, it.icon) }
        ?: Style(Math.floorMod(normalize(name).hashCode(), LEGACY_COLOR_COUNT), DEFAULT_ICON)

    fun matches(preset: Preset, query: String) = preset.searchKeys.any { matchesName(it, query) }

    fun matchesName(key: String, query: String): Boolean {
        if (key.contains(query)) return true
        val words = key.split(' ')
        return query.split(' ').all { token -> words.any { it.startsWith(token) } }
    }

    internal fun legacyStyleFor(name: String): Style {
        val key = name.trim().lowercase(Locale.ROOT)
        val old = legacyKeys[key]
        return old?.let { Style(it.color, it.icon) }
            ?: Style(Math.floorMod(key.hashCode(), LEGACY_COLOR_COUNT), DEFAULT_ICON)
    }

    internal fun upgradeLegacy(subject: SubjectEntity): SubjectEntity {
        val preset = presetFor(subject.name) ?: return subject
        val old = legacyStyleFor(subject.name)
        val unstyled = subject.color == 0 && subject.icon == DEFAULT_ICON
        return subject.copy(
            catalogId = preset.id,
            color = if (unstyled || subject.color == old.color) preset.color else subject.color,
            icon = if (subject.icon == old.icon) preset.icon else subject.icon
        )
    }

    fun existing(subjects: Collection<SubjectEntity>, name: String): SubjectEntity? {
        val key = nameKey(name)
        return subjects.firstOrNull { nameKey(it.name) == key }
            ?: presetFor(name)?.let { preset -> subjects.firstOrNull { it.catalogId == preset.id } }
    }
}

fun styledSubject(name: String): SubjectEntity {
    val trimmed = name.trim()
    val preset = SubjectCatalog.presetFor(trimmed)
    val style = SubjectCatalog.styleFor(trimmed)
    return SubjectEntity(name = preset?.name ?: trimmed, color = style.color, icon = style.icon, catalogId = preset?.id)
}

internal fun AppConfig.withRecentSubject(id: String) =
    copy(recentSubjectIds = (listOf(id) + recentSubjectIds.filterNot { it == id }).take(8))
