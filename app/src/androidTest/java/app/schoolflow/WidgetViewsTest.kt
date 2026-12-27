package app.schoolflow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.GradeEntity
import app.schoolflow.data.LessonEntity
import app.schoolflow.data.SchoolData
import app.schoolflow.data.SubjectEntity
import app.schoolflow.domain.status
import app.schoolflow.widget.WidgetKind
import app.schoolflow.widget.WidgetRenderer
import app.schoolflow.widget.WidgetSnapshot
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class WidgetViewsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val date = LocalDate.of(2026, 12, 7)
    private val zone = ZoneId.of("Europe/Moscow")
    private val subjects = listOf(
        SubjectEntity("math", "Математика", 0, "math"),
        SubjectEntity("physics", "Физика", 6, "atom"),
        SubjectEntity("history", "История", 3, "clock"),
        SubjectEntity("geography", "География", 5, "globe")
    )
    private val data = SchoolData(subjects = subjects, lessons = listOf(
        lesson(1, 480, 525),
        lesson(2, 535, 580, "305"),
        lesson(3, 595, 640, "302"),
        lesson(4, 655, 705, "307")
    ), grades = listOf(
        GradeEntity(subjectId = "math", value = 5, weight = 1.0, typeId = "answer", epochDay = date.toEpochDay()),
        GradeEntity(subjectId = "math", value = 4, weight = 1.0, typeId = "answer", epochDay = date.toEpochDay())
    ))

    @Test fun rendersEveryStateAndHidesAbsentData() {
        instrumentation.runOnMainSync {
            val kind = WidgetKind.WIDE
            val before = view(kind, data, 479)
            assertEquals("Математика", before.text(R.id.widget_primary))
            assertEquals("08:00", before.text(R.id.widget_secondary))
            assertTrue(before.findViewById<Chronometer>(R.id.widget_clock).isCountDown)
            assertEquals(View.GONE, before.findViewById<View>(R.id.widget_progress).visibility)

            val during = view(kind, data, 555)
            assertEquals("Физика", during.text(R.id.widget_primary))
            assertEquals("08:55–09:40 · Каб. 305", during.text(R.id.widget_secondary))
            assertEquals("Далее в 09:55 · История", during.text(R.id.widget_next))
            assertEquals("Каб. 302", during.text(R.id.widget_next_room))
            assertTrue(during.findViewById<ProgressBar>(R.id.widget_progress).progress in 40..49)

            val compact = view(WidgetKind.SMALL, data, 555)
            assertEquals("Каб. 305", compact.text(R.id.widget_room))
            assertEquals("08:55–09:40", compact.text(R.id.widget_secondary))
            val smallRoom = compact.findViewById<TextView>(R.id.widget_room)
            assertEquals(0, smallRoom.layout.getEllipsisCount(0))

            val pause = view(kind, data, 580)
            assertEquals("Перемена", pause.text(R.id.widget_header))
            assertEquals("История", pause.text(R.id.widget_primary))
            assertEquals("09:55 · Каб. 302", pause.text(R.id.widget_secondary))
            assertEquals(View.VISIBLE, pause.findViewById<View>(R.id.widget_clock).visibility)

            val finished = view(kind, data, 705)
            assertEquals("Уроки закончились", finished.text(R.id.widget_primary))
            assertEquals("Завершено: 4 из 4", finished.text(R.id.widget_secondary))
            assertTrue(finished.text(R.id.widget_next).contains("08:00"))
            assertEquals(View.GONE, finished.findViewById<View>(R.id.widget_clock).visibility)

            val dayOff = view(kind, data, 1440)
            assertEquals("Сегодня выходной", dayOff.text(R.id.widget_primary))
            assertTrue(dayOff.text(R.id.widget_secondary).contains("08:00"))

            val empty = view(kind, SchoolData(), 500)
            assertEquals("Расписание не настроено", empty.text(R.id.widget_primary))
            assertTrue(empty.isClickable)
            assertEquals(View.GONE, empty.findViewById<View>(R.id.widget_clock).visibility)

            val missing = view(kind, data.copy(subjects = emptyList()), 500)
            assertEquals(View.GONE, missing.findViewById<View>(R.id.widget_primary).visibility)
            assertEquals(View.GONE, missing.findViewById<View>(R.id.widget_dot).visibility)
            assertEquals("08:00–08:45", missing.text(R.id.widget_secondary))

            val grades = view(WidgetKind.GRADES, data, 500)
            assertEquals("4,50", grades.text(R.id.widget_primary))
            val mean = grades.findViewById<TextView>(R.id.widget_primary)
            assertTrue(mean.height >= mean.layout.height)
        }
    }

    @Test fun timetableUsesSpaceForTheCurrentLessonAndCountsOverflow() {
        val full = data.copy(subjects = subjects.map { it.copy(name = "Длинное название предмета и ещё несколько слов") },
            lessons = (1..24).map { lesson(it, (it - 1) * 55, (it - 1) * 55 + 50, "302") })
        instrumentation.runOnMainSync {
            val short = view(WidgetKind.DAY, full, 550, 210, 235)
            val rows = short.findViewById<ViewGroup>(R.id.widget_rows)
            assertTrue(rows.childCount in 2..12)
            assertEquals("Ещё уроков: ${24 - rows.childCount}", short.text(R.id.widget_overflow))
            assertTrue((0 until rows.childCount).any {
                rows.getChildAt(it).findViewById<View>(R.id.widget_position).contentDescription?.contains("Текущий урок") == true
            })
            assertTrue((0 until rows.childCount).any {
                rows.getChildAt(it).findViewById<View>(R.id.widget_position).contentDescription?.contains("Завершённый") == true
            })
            val tall = view(WidgetKind.DAY, full, 550, 300, 450)
            assertTrue(tall.findViewById<ViewGroup>(R.id.widget_rows).childCount > rows.childCount)
            val first = rows.getChildAt(0).findViewById<TextView>(R.id.widget_interval)
            assertEquals(0, first.layout.getEllipsisCount(0))
            assertTrue(rows.getChildAt(rows.childCount - 1).bottom <= rows.height)
        }
    }

    @Test fun previewCardsCanBeRenderedAtTheirLauncherSizes() {
        val record = InstrumentationRegistry.getArguments().getString("writeWidgetPreviews") == "true"
        instrumentation.runOnMainSync {
            WidgetKind.entries.forEach { kind ->
                val root = view(kind, data, 555)
                assertEquals(View.VISIBLE, root.findViewById<View>(
                    if (kind == WidgetKind.DAY) R.id.widget_lesson_line else R.id.widget_primary
                ).visibility)
                if (record) {
                    val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                    root.draw(Canvas(image))
                    File(context.cacheDir, "widget_preview_${kind.name.lowercase()}.png").outputStream().use {
                        check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                    image.recycle()
                }
            }
        }
    }

    private fun lesson(position: Int, start: Int, end: Int, room: String = "") = LessonEntity(
        id = "lesson-$position", subjectId = subjects[(position - 1) % subjects.size].id, weekday = 1,
        position = position, room = room, startMinute = start, endMinute = end
    )

    private fun view(kind: WidgetKind, value: SchoolData, minute: Int, width: Int = kind.width, height: Int = kind.height): View {
        val time = date.atStartOfDay(zone).plusMinutes(minute.toLong())
        val result = WidgetRenderer(context).createViews(kind, WidgetSnapshot(value, value.status(time)),
            width.toFloat(), height.toFloat()).apply(context, FrameLayout(context))
        val density = context.resources.displayMetrics.density
        fun spec(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * density).roundToInt(), View.MeasureSpec.EXACTLY)
        result.measure(spec(width), spec(height))
        result.layout(0, 0, result.measuredWidth, result.measuredHeight)
        return result
    }

    private fun View.text(id: Int) = findViewById<TextView>(id).text.toString()
}
