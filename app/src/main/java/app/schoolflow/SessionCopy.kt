package app.schoolflow

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import app.schoolflow.data.SessionKind
import app.schoolflow.ui.LocalSchoolConfig

internal fun SessionKind.text(@StringRes id: Int, vararg arguments: Any?): String =
    copyText(resource(id), *arguments)

internal fun SessionKind.resource(@StringRes id: Int): Int = if (this == SessionKind.PAIRS) pairResource(id) else id

@Composable
internal fun sessionText(@StringRes id: Int, vararg arguments: Any?): String =
    LocalSchoolConfig.current.sessionKind.text(id, *arguments)

private fun pairResource(@StringRes id: Int): Int = when (id) {
    R.string.nav_schedule_short -> R.string.pairs_nav_schedule_short
    R.string.copy_prodolzhitel_nost_uroka_min -> R.string.pairs_prodolzhitel_nost_uroka_min
    R.string.copy_vremya_urokov_peresekaetsya_ili_poryadok_intervalov_nekor -> R.string.pairs_vremya_urokov_peresekaetsya_ili_poryadok_intervalov_nekor
    R.string.copy_ukazhite_vremya_kazhdogo_uroka_ili_naznach_te_shablon_zvo -> R.string.pairs_ukazhite_vremya_kazhdogo_uroka_ili_naznach_te_shablon_zvo
    R.string.copy_uroki_ne_zaplanirovany -> R.string.pairs_uroki_ne_zaplanirovany
    R.string.copy_dobav_te_uroki_v_shablon_nedeli_ili_izmenite_etu_datu -> R.string.pairs_dobav_te_uroki_v_shablon_nedeli_ili_izmenite_etu_datu
    R.string.copy_nastroit_uroki -> R.string.pairs_nastroit_uroki
    R.string.copy_na_etot_den_uroki_poka_ne_dobavleny -> R.string.pairs_na_etot_den_uroki_poka_ne_dobavleny
    R.string.copy_dobavit_urok -> R.string.pairs_dobavit_urok
    R.string.copy_peretaschit_urok -> R.string.pairs_peretaschit_urok
    R.string.copy_udalit_urok_2 -> R.string.pairs_udalit_urok_2
    R.string.copy_zamenit_uroki -> R.string.pairs_zamenit_uroki
    R.string.copy_uroki_peremeny_i_zadaniya -> R.string.pairs_uroki_peremeny_i_zadaniya
    R.string.copy_pered_nachalom_uroka -> R.string.pairs_pered_nachalom_uroka
    R.string.copy_otsenok_uroki_otsenki_i_zadaniya_po_etomu_predmetu_budut -> R.string.pairs_otsenok_uroki_otsenki_i_zadaniya_po_etomu_predmetu_budut
    R.string.copy_sleduyuschiy_urok -> R.string.pairs_sleduyuschiy_urok
    R.string.copy_ostalos_urokov -> R.string.pairs_ostalos_urokov
    R.string.copy_seychas_idet_urok -> R.string.pairs_seychas_idet_urok
    R.string.copy_urok -> R.string.pairs_urok
    R.string.copy_segodnya_bez_urokov -> R.string.pairs_segodnya_bez_urokov
    R.string.copy_do_kontsa_uroka -> R.string.pairs_do_kontsa_uroka
    R.string.copy_do_sleduyuschego_uroka -> R.string.pairs_do_sleduyuschego_uroka
    R.string.copy_proshlo_uroka -> R.string.pairs_proshlo_uroka
    R.string.copy_urok_2 -> R.string.pairs_urok_2
    R.string.copy_urok_nedostupen -> R.string.pairs_urok_nedostupen
    R.string.copy_otsenki_na_uroke -> R.string.pairs_otsenki_na_uroke
    R.string.copy_skoro_urok -> R.string.pairs_skoro_urok
    R.string.copy_urokov_net -> R.string.pairs_urokov_net
    R.string.schedule_until_lesson -> R.string.pairs_schedule_until_lesson
    R.string.schedule_fewer_lessons -> R.string.pairs_schedule_fewer_lessons
    R.string.schedule_lesson_count -> R.string.pairs_schedule_lesson_count
    R.string.schedule_lesson_details -> R.string.pairs_schedule_lesson_details
    R.string.schedule_time_required -> R.string.pairs_schedule_time_required
    R.string.schedule_check_intervals -> R.string.pairs_schedule_check_intervals
    R.string.schedule_break_hint -> R.string.pairs_schedule_break_hint
    R.string.schedule_on_day -> R.string.pairs_schedule_on_day
    R.string.setup_first_lesson -> R.string.pairs_setup_first_lesson
    R.string.setup_varied_lessons -> R.string.pairs_setup_varied_lessons
    R.string.setup_subject_label -> R.string.pairs_setup_subject_label
    R.string.schedule_day_summary -> R.string.pairs_schedule_day_summary
    R.string.copy_do_kontsa_zanyatiy -> R.string.pairs_copy_do_kontsa_zanyatiy
    R.string.copy_do_nachala_zanyatiy -> R.string.pairs_copy_do_nachala_zanyatiy
    R.string.copy_zanyatiya_zakonchilis -> R.string.pairs_copy_zanyatiya_zakonchilis
    R.string.copy_blizhayshie_zanyatiya_poka_ne_zaplanirovany -> R.string.pairs_copy_blizhayshie_zanyatiya_poka_ne_zaplanirovany
    R.string.copy_otvet_na_uroke -> R.string.pairs_copy_otvet_na_uroke
    R.string.widget_overflow -> R.string.pairs_widget_overflow
    R.string.widget_completed_row -> R.string.pairs_widget_completed_row
    R.string.widget_current_row -> R.string.pairs_widget_current_row
    R.string.widget_count_before -> R.string.pairs_widget_count_before
    R.string.widget_before_short -> R.string.pairs_widget_before_short
    R.string.widget_caption_lesson -> R.string.pairs_widget_caption_lesson
    R.string.widget_caption_before -> R.string.pairs_widget_caption_before
    R.string.widget_caption_waiting -> R.string.pairs_widget_caption_waiting
    R.string.widget_caption_before_short -> R.string.pairs_widget_caption_before_short
    R.string.widget_preview_moment_before -> R.string.pairs_widget_preview_moment_before
    R.string.setup_days_description -> R.string.pairs_setup_days_description
    R.string.setup_counts -> R.string.pairs_setup_counts
    R.string.setup_times -> R.string.pairs_setup_times
    R.string.setup_finishes -> R.string.pairs_setup_finishes
    R.string.setup_time_error -> R.string.pairs_setup_time_error
    R.string.setup_no_breaks -> R.string.pairs_setup_no_breaks
    R.string.setup_copy_description -> R.string.pairs_setup_copy_description
    R.string.widget_caption_next -> R.string.pairs_widget_caption_next
    R.string.widget_caption_lesson_short -> R.string.pairs_widget_caption_lesson_short
    R.string.widget_caption_waiting_short -> R.string.pairs_widget_caption_waiting_short
    R.string.widget_caption_next_short -> R.string.pairs_widget_caption_next_short
    R.string.copy_urokov_v_den -> R.string.pairs_copy_urokov_v_den
    R.string.copy_urokov_na_segodnya_net -> R.string.pairs_copy_urokov_na_segodnya_net
    R.string.copy_udalit_urok -> R.string.pairs_copy_udalit_urok
    R.string.copy_urok_udalen -> R.string.pairs_copy_urok_udalen
    R.string.copy_novyy_urok -> R.string.pairs_copy_novyy_urok
    R.string.copy_redaktirovat_urok -> R.string.pairs_copy_redaktirovat_urok
    R.string.copy_sohranit_urok -> R.string.pairs_copy_sohranit_urok
    R.string.copy_urok_sohranen -> R.string.pairs_copy_urok_sohranen
    R.string.subjects_choose_for_lesson -> R.string.pairs_subjects_choose_for_lesson
    R.string.copy_zavershen -> R.string.pairs_zavershen
    else -> id
}


// Widget controls use labels also shown in saved configurations and accessibility descriptions.
internal fun SessionKind.widgetLabel(label: String): String = when {
    this != SessionKind.PAIRS -> label
    else -> pairWidgetLabels[label] ?: label
}

private val pairWidgetLabels = mapOf(
    "Текущий урок" to "Текущая пара", "Следующий урок" to "Следующая пара", "Предыдущий урок" to "Предыдущая пара",
    "Оставшиеся уроки" to "Оставшиеся пары", "Завершённые уроки" to "Завершённые пары",
    "Всего уроков" to "Всего пар", "Список уроков" to "Список пар", "Номер урока" to "Номер пары",
    "Время урока" to "Время пары", "Время занятия" to "Время пары",
    "Начало урока" to "Начало пары", "Конец урока" to "Конец пары",
    "Продолжительность урока" to "Продолжительность пары", "Цвет урока" to "Цвет пары",
    "Процент урока" to "Процент пары", "Время до следующего урока" to "Время до следующей пары",
    "Завершённый урок" to "Завершённая пара", "Активный урок" to "Активная пара",
    "Будущий урок" to "Будущая пара", "Фон текущего урока" to "Фон текущей пары",
    "Фон следующего урока" to "Фон следующей пары", "До конца урока 7 минут" to "До конца пары 7 минут",
    "84% урока прошло" to "84% пары прошло", "Урок" to "Пара", "До уроков" to "До пар",
    "До следующего урока" to "До следующей пары", "Таймер до конца урока" to "Таймер до конца пары",
    "Время начала и окончания урока" to "Время начала и окончания пары"
)
