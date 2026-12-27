package app.schoolflow.ui

import app.schoolflow.copyText
import app.schoolflow.R

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.schoolflow.SchoolViewModel
import app.schoolflow.data.*
import java.time.LocalDate

private enum class StudyEditor { MAIN, YEAR, PERIOD, HOLIDAY }

@Composable
fun StudySettings(data: SchoolData, today: LocalDate, vm: SchoolViewModel, close: () -> Unit) {
    var editor by rememberSaveable { mutableStateOf(StudyEditor.MAIN) }
    var year by remember { mutableStateOf<AcademicYearEntity?>(null) }
    var period by remember { mutableStateOf<AcademicPeriodEntity?>(null) }
    var holiday by remember { mutableStateOf<HolidayEntity?>(null) }
    var deletingYear by remember { mutableStateOf<AcademicYearEntity?>(null) }
    var deletingPeriod by remember { mutableStateOf<AcademicPeriodEntity?>(null) }
    var deletingHoliday by remember { mutableStateOf<HolidayEntity?>(null) }
    val startYear = if (today.monthValue >= 9) today.year else today.year - 1
    val fallbackStart = LocalDate.of(startYear, 9, 1)
    val fallbackEnd = LocalDate.of(startYear + 1, 5, 31)
    val main = { editor = StudyEditor.MAIN }
    when (editor) {
        StudyEditor.MAIN -> FlowSheet(copyText(R.string.copy_uchebnyy_protsess), close) {
            Section(copyText(R.string.setup_kind))
            Choices(SessionKind.entries, data.config.sessionKind, { sessionKindLabel(it) }) { kind ->
                vm.edit { it.copy(config = it.config.copy(sessionKind = kind)) }
            }
            Section(copyText(R.string.copy_uchebnye_dni))
            weekdays.forEachIndexed { index, name ->
                val day = index + 1
                SwitchLine(name, day in data.config.studyDays, { checked ->
                    vm.edit {
                        val days = if (checked) it.config.studyDays + day else it.config.studyDays - day
                        it.copy(config = it.config.copy(studyDays = days))
                    }
                })
            }
            Section(copyText(R.string.copy_uchebnye_gody)) {
                ActionIcon(Glyph.PLUS, copyText(R.string.copy_dobavit_uchebnyy_god)) { year = null; editor = StudyEditor.YEAR }
            }
            if (data.years.isEmpty()) Quiet(copyText(R.string.copy_zadayte_granitsy_dlya_rascheta_godovyh_pokazateley))
            data.years.forEach { row ->
                EditableRecord("${dateLabel(LocalDate.ofEpochDay(row.startDay))} — ${dateLabel(LocalDate.ofEpochDay(row.endDay))}",
                    null, { year = row; editor = StudyEditor.YEAR }, { deletingYear = row })
            }
            Section(copyText(R.string.copy_chetverti_i_polugodiya)) {
                if (data.years.isNotEmpty()) ActionIcon(Glyph.PLUS, copyText(R.string.copy_dobavit_uchebnyy_period)) { period = null; editor = StudyEditor.PERIOD }
            }
            if (data.periods.isEmpty()) Quiet(copyText(R.string.copy_dobav_te_periody_posle_nastroyki_uchebnogo_goda))
            data.periods.forEach { row ->
                EditableRecord(row.name, "${dateLabel(LocalDate.ofEpochDay(row.startDay))} — ${dateLabel(LocalDate.ofEpochDay(row.endDay))}",
                    { period = row; editor = StudyEditor.PERIOD }, { deletingPeriod = row })
            }
            Section(copyText(R.string.copy_kanikuly_i_vyhodnye)) {
                ActionIcon(Glyph.PLUS, copyText(R.string.copy_dobavit_vyhodnye)) { holiday = null; editor = StudyEditor.HOLIDAY }
            }
            if (data.holidays.isEmpty()) Quiet(copyText(R.string.copy_v_uchebnom_kalendare_net_dopolnitel_nyh_vyhodnyh))
            data.holidays.forEach { row ->
                EditableRecord(row.name, "${holidayName(row.kind)} · ${dateShort(LocalDate.ofEpochDay(row.startDay))} — ${dateShort(LocalDate.ofEpochDay(row.endDay))}",
                    { holiday = row; editor = StudyEditor.HOLIDAY }, { deletingHoliday = row })
            }
        }
        StudyEditor.YEAR -> {
            val existing = year
            DateSpanEditor(if (existing == null) copyText(R.string.copy_novyy_uchebnyy_god) else copyText(R.string.copy_granitsy_uchebnogo_goda),
                existing?.startDay ?: fallbackStart.toEpochDay(), existing?.endDay ?: fallbackEnd.toEpochDay(), main, null) { start, end, _ ->
                val saved = AcademicYearEntity(existing?.id ?: newId(), start, end)
                vm.edit(copyText(R.string.copy_uchebnyy_god_sohranen), complete = main) {
                    it.copy(years = it.years.filterNot { it.id == saved.id } + saved)
                }
            }
        }
        StudyEditor.PERIOD -> {
            val existing = period
            var selected by rememberSaveable { mutableStateOf(existing?.yearId ?: data.years.lastOrNull()?.id.orEmpty()) }
            var kind by rememberSaveable { mutableStateOf(existing?.kind ?: PeriodKind.QUARTER) }
            val assigned = data.years.firstOrNull { it.id == selected }
            DateSpanEditor(if (existing == null) copyText(R.string.copy_novyy_uchebnyy_period) else copyText(R.string.copy_uchebnyy_period),
                existing?.startDay ?: assigned?.startDay ?: fallbackStart.toEpochDay(),
                existing?.endDay ?: assigned?.endDay ?: fallbackEnd.toEpochDay(), main, existing?.name ?: "",
                extra = {
                    SelectField(copyText(R.string.copy_uchebnyy_god), data.years, assigned, {
                        "${LocalDate.ofEpochDay(it.startDay).year}/${LocalDate.ofEpochDay(it.endDay).year}"
                    }) { selected = it.id }
                    Choices(PeriodKind.entries, kind, {
                        when (it) {
                            PeriodKind.QUARTER -> copyText(R.string.copy_chetvert)
                            PeriodKind.TRIMESTER -> "Триместр"
                            PeriodKind.HALF -> copyText(R.string.copy_polugodie)
                        }
                    }) { kind = it }
                }) { start, end, name ->
                if (assigned != null) {
                    val saved = AcademicPeriodEntity(existing?.id ?: newId(), assigned.id, kind, name, start, end)
                    vm.edit(copyText(R.string.copy_period_sohranen), complete = main) {
                        it.copy(periods = it.periods.filterNot { it.id == saved.id } + saved)
                    }
                }
            }
        }
        StudyEditor.HOLIDAY -> {
            val existing = holiday
            var kind by rememberSaveable { mutableStateOf(existing?.kind ?: HolidayKind.DAY_OFF) }
            DateSpanEditor(if (existing == null) copyText(R.string.copy_dobavit_vyhodnye) else copyText(R.string.copy_vyhodnye),
                existing?.startDay ?: today.toEpochDay(), existing?.endDay ?: today.toEpochDay(), main, existing?.name ?: "",
                extra = { Choices(HolidayKind.entries, kind, ::holidayLabel) { kind = it } }) { start, end, name ->
                val saved = HolidayEntity(existing?.id ?: newId(), name, start, end, kind)
                vm.edit(copyText(R.string.copy_kalendar_obnovlen), complete = main) {
                    it.copy(holidays = it.holidays.filterNot { it.id == saved.id } + saved)
                }
            }
        }
    }
    deletingYear?.let { row ->
        Confirm(copyText(R.string.copy_udalit_uchebnyy_god), copyText(R.string.copy_nastroennye_periody_etogo_goda_budut_udaleny_otsenki_osta),
            copyText(R.string.copy_udalit), { deletingYear = null }) {
            vm.edit(copyText(R.string.copy_uchebnyy_god_udalen), complete = { deletingYear = null }) {
                val removedPeriodIds = it.periods.filter { p -> p.yearId == row.id }.mapTo(mutableSetOf()) { p -> p.id }
                it.copy(
                    years = it.years.filterNot { y -> y.id == row.id },
                    periods = it.periods.filterNot { p -> p.yearId == row.id },
                    grades = it.grades.map { g -> if (g.periodId in removedPeriodIds) g.copy(periodId = null) else g }
                )
            }
        }
    }
    deletingPeriod?.let { row ->
        Confirm(copyText(R.string.copy_udalit_period), row.name, copyText(R.string.copy_udalit), { deletingPeriod = null }) {
            vm.edit(copyText(R.string.copy_period_udalen), complete = { deletingPeriod = null }) {
                it.copy(
                    periods = it.periods.filterNot { p -> p.id == row.id },
                    grades = it.grades.map { g -> if (g.periodId == row.id) g.copy(periodId = null) else g }
                )
            }
        }
    }
    deletingHoliday?.let { row ->
        Confirm(copyText(R.string.copy_ubrat_vyhodnye), row.name, copyText(R.string.copy_udalit), { deletingHoliday = null }) {
            vm.edit(copyText(R.string.copy_kalendar_obnovlen), complete = { deletingHoliday = null }) { it.copy(holidays = it.holidays.filterNot { it.id == row.id }) }
        }
    }
}

@Composable
private fun EditableRecord(title: String, subtitle: String?, edit: () -> Unit, delete: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) Caption(subtitle)
        }
        ActionIcon(Glyph.EDIT, copyText(R.string.copy_redaktirovat), onClick = edit)
        ActionIcon(Glyph.TRASH, copyText(R.string.copy_udalit), onClick = delete)
    }
}

private fun holidayName(kind: HolidayKind) = when (kind) {
    HolidayKind.VACATION -> copyText(R.string.copy_kanikuly)
    HolidayKind.PUBLIC -> copyText(R.string.copy_prazdnik)
    HolidayKind.DAY_OFF -> copyText(R.string.copy_razovyy_vyhodnoy)
}

@Composable
private fun holidayLabel(kind: HolidayKind) = holidayName(kind)

@Composable
private fun DateSpanEditor(title: String, start: Long, end: Long, close: () -> Unit, initialName: String?,
                           extra: @Composable ColumnScope.() -> Unit = {}, save: (Long, Long, String) -> Unit) {
    var from by rememberSaveable { mutableLongStateOf(start) }
    var to by rememberSaveable { mutableLongStateOf(end) }
    var name by rememberSaveable { mutableStateOf(initialName.orEmpty()) }
    FlowSheet(title, close) {
        extra()
        if (initialName != null) Field(copyText(R.string.copy_nazvanie), name, { name = it })
        DayField(copyText(R.string.copy_nachalo), LocalDate.ofEpochDay(from)) { from = it.toEpochDay() }
        DayField(copyText(R.string.copy_okonchanie), LocalDate.ofEpochDay(to)) { to = it.toEpochDay() }
        if (from > to) Quiet(copyText(R.string.copy_nachalo_dolzhno_predshestvovat_okonchaniyu))
        MainButton(copyText(R.string.copy_sohranit), from <= to && (initialName == null || name.isNotBlank())) { save(from, to, name.trim()) }
    }
}
