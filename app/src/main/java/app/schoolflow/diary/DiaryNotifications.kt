package app.schoolflow.diary

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.schoolflow.MainActivity
import app.schoolflow.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local Android notifications for newly synced diary grades and homework / ЦДЗ.
 * Respects Android 13+ POST_NOTIFICATIONS permission and per-account preferences.
 */
@Singleton
class DiaryNotificationHelper @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val manager by lazy { context.getSystemService(NotificationManager::class.java) }

    fun ensureChannel() {
        runCatching {
            val notifManager = manager ?: return
            val existing = notifManager.getNotificationChannel(CHANNEL_ID)
            if (existing != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Обновления электронного дневника",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Уведомления о новых оценках, домашних заданиях и ЦДЗ после синхронизации"
            }
            notifManager.createNotificationChannel(channel)
        }
    }

    fun notifyNewItems(
        providerLabel: String,
        newGrades: List<String>,
        newHomework: List<String>,
        allowGrades: Boolean,
        allowHomework: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel()
        if (allowGrades && newGrades.isNotEmpty()) {
            val title = if (newGrades.size == 1) "Новая оценка ($providerLabel)" else "Новые оценки: ${newGrades.size} ($providerLabel)"
            val body = newGrades.take(3).joinToString(" · ")
            dispatch(NOTIF_ID_GRADES, title, body, MainActivity.ACTION_GRADES)
        }
        if (allowHomework && newHomework.isNotEmpty()) {
            val title = if (newHomework.size == 1) "Новое задание ($providerLabel)" else "Новые задания: ${newHomework.size} ($providerLabel)"
            val body = newHomework.take(3).joinToString(" · ")
            dispatch(NOTIF_ID_HOMEWORK, title, body, MainActivity.ACTION_TASKS)
        }
    }

    private fun dispatch(id: Int, title: String, body: String, action: String) {
        val intent = Intent(context, MainActivity::class.java).apply {
            this.action = action
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { manager?.notify(id, notification) }
    }

    private companion object {
        const val CHANNEL_ID = "schoolflow_diary_updates"
        const val NOTIF_ID_GRADES = 4101
        const val NOTIF_ID_HOMEWORK = 4102
    }
}
