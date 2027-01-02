package com.onegallery.sync.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import com.onegallery.sync.MainActivity
import com.onegallery.sync.R

/**
 * Notificação compartilhada: serviço em 1º plano e [androidx.work.CoroutineWorker.setForeground].
 * Com o serviço já promovido, a atualização usa [NotificationManager.notify] e não chama
 * startForegroundService de novo. Um start novo a cada mudança de percentual estoura o
 * prazo do Android se a thread principal estiver ocupada com a grade.
 */
object SyncForegroundNotifications {
    /** v2: IMPORTANCE_DEFAULT para aparecer na barra de status (v1 era LOW). */
    const val CHANNEL_ID = "onegallery_sync_v2"
    /** Canal silencioso: o serviço sobe na hora, sem ícone na barra. */
    const val QUIET_CHANNEL_ID = "onegallery_sync_quiet_v2"
    private const val LEGACY_QUIET_CHANNEL_ID = "onegallery_sync_quiet"
    const val NOTIFICATION_ID = 4101
    /** A notificação visível só entra se o trabalho ainda estiver rodando depois disso. */
    const val VISIBLE_DELAY_MS = 5_000L
    /** Outro id: o worker de miniaturas não pode apagar a notificação do sync ao terminar. */
    const val THUMBNAIL_NOTIFICATION_ID = 4102

    @Volatile
    var visibleNotificationAllowed: Boolean = false

    fun notificationsEnabled(context: Context): Boolean {
        val app = context.applicationContext as? com.onegallery.sync.OneGalleryApplication
        return app?.syncPreferencesOrNull()?.notificationsEnabled ?: false
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(NOTIFICATION_ID)
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.sync_notification_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.sync_notification_channel_desc)
            setShowBadge(true)
        }
        manager.createNotificationChannel(channel)
        manager.deleteNotificationChannel(LEGACY_QUIET_CHANNEL_ID)
        val existingQuiet = manager.getNotificationChannel(QUIET_CHANNEL_ID)
        if (existingQuiet != null && existingQuiet.importance > NotificationManager.IMPORTANCE_MIN) {
            manager.deleteNotificationChannel(QUIET_CHANNEL_ID)
        }
        val quiet = NotificationChannel(
            QUIET_CHANNEL_ID,
            context.getString(R.string.sync_notification_channel),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = context.getString(R.string.sync_notification_channel_desc)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
        }
        manager.createNotificationChannel(quiet)
    }

    fun buildNotification(
        context: Context,
        message: String,
        percent: Int? = null,
        indeterminate: Boolean = percent == null,
    ): Notification {
        val openApp = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val visible = visibleNotificationAllowed && notificationsEnabled(context)
        val builder = NotificationCompat.Builder(context, if (visible) CHANNEL_ID else QUIET_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle(context.getString(R.string.sync_notification_title))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(!visible)
            .setShowWhen(visible)
            .setLocalOnly(!visible)
            .setPriority(
                if (visible) NotificationCompat.PRIORITY_DEFAULT
                else NotificationCompat.PRIORITY_MIN,
            )
        if (visible) {
            builder
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            if (percent != null) {
                builder.setProgress(100, percent, false)
            } else if (indeterminate) {
                builder.setProgress(0, 0, true)
            }
        } else {
            // O Android exige a notificação do serviço. Sem a chave, sem passo e sem percentual.
            builder.setContentText(" ")
        }
        builder
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(
                if (visible) NotificationCompat.VISIBILITY_PUBLIC
                else NotificationCompat.VISIBILITY_SECRET,
            )
            .setForegroundServiceBehavior(
                if (visible) NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
                else NotificationCompat.FOREGROUND_SERVICE_DEFERRED,
            )
        return builder.build()
    }

    fun foregroundInfo(
        context: Context,
        message: String,
        notificationId: Int = NOTIFICATION_ID,
        percent: Int? = null,
        indeterminate: Boolean = percent == null,
    ): ForegroundInfo {
        ensureChannel(context)
        val notification = buildNotification(context, message, percent, indeterminate)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }
}
