package com.gyrex.relaydrop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle

object RelayNotifications {
    const val CHANNEL_SERVICE = "relay_service"
    const val CHANNEL_INCOMING = "relay_incoming"
    const val CHANNEL_FLOATING = "relay_floating"
    const val SERVICE_NOTIFICATION_ID = 1
    const val INCOMING_NOTIFICATION_ID = 2
    const val FLOATING_NOTIFICATION_ID = 3
    private const val EXTRA_CURRENT_ITEM_ID = "current_item_id"

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_SERVICE) == null) {
            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                "后台广播监听",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "保持局域网 UDP 8788 实时接收"
                setShowBadge(false)
            }
            manager.createNotificationChannel(serviceChannel)
        }
        if (manager.getNotificationChannel(CHANNEL_INCOMING) == null) {
            val incomingChannel = NotificationChannel(
                CHANNEL_INCOMING,
                "新消息提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "收到新的局域网文本、图像或文件时弹出提示"
                enableVibration(true)
            }
            manager.createNotificationChannel(incomingChannel)
        }
        if (manager.getNotificationChannel(CHANNEL_FLOATING) == null) {
            val floatingChannel = NotificationChannel(
                CHANNEL_FLOATING,
                "悬浮面板",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "保持桌面快捷方式打开的悬浮面板"
                setShowBadge(false)
            }
            manager.createNotificationChannel(floatingChannel)
        }
    }

    fun buildServiceNotification(context: Context): Notification {
        ensureChannels(context)
        val openIntent = PendingIntent.getActivity(
            context,
            10,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getBroadcast(
            context,
            11,
            Intent(context, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_STOP_SERVICE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_SERVICE)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context).setPriority(Notification.PRIORITY_MIN)
        }

        return builder
            .setSmallIcon(R.drawable.ic_relaydrop)
            .setContentTitle("RelayDrop 监听中")
            .setContentText("实时接收中")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_relaydrop),
                    "停止监听",
                    stopIntent
                ).build()
            )
            .build()
    }

    fun buildFloatingServiceNotification(context: Context): Notification {
        ensureChannels(context)
        val openIntent = PendingIntent.getActivity(
            context,
            12,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_FLOATING)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context).setPriority(Notification.PRIORITY_MIN)
        }

        return builder
            .setSmallIcon(R.drawable.ic_relaydrop)
            .setContentTitle("RelayDrop 悬浮面板已开启")
            .setContentText("再次点击桌面「悬浮面板」快捷方式可关闭")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    fun showIncomingItem(
        context: Context,
        item: RelayItem,
        @Suppress("UNUSED_PARAMETER") thumbnailBytes: ByteArray?,
        sourceUrl: String?
    ) {
        ensureChannels(context)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val notificationId = INCOMING_NOTIFICATION_ID

        val openAppIntent = PendingIntent.getActivity(
            context,
            20,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = PendingIntent.getBroadcast(
            context,
            21,
            Intent(context, NotificationActionReceiver::class.java).apply {
                action = NotificationActionReceiver.ACTION_DISMISS
                putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_INCOMING)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
        }

        builder
            .setSmallIcon(R.drawable.ic_relaydrop)
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setExtras(Bundle().apply { putString(EXTRA_CURRENT_ITEM_ID, item.id) })

        if (item.type == "text") {
            val preview = item.text.orEmpty()
            builder.setContentTitle("收到文本")

            val copyIntent = PendingIntent.getBroadcast(
                context,
                22,
                Intent(context, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_COPY
                    putExtra(NotificationActionReceiver.EXTRA_ITEM_ID, item.id)
                    putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                    putExtra(
                        NotificationActionReceiver.EXTRA_FALLBACK_TEXT,
                        preview.take(32_768)
                    )
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_relaydrop),
                    "复制",
                    copyIntent
                ).build()
            )
        } else {
            val title = if (item.isImage) "收到图像" else "收到文件"
            builder.setContentTitle(title)

            val downloadIntent = PendingIntent.getBroadcast(
                context,
                23,
                Intent(context, NotificationActionReceiver::class.java).apply {
                    action = NotificationActionReceiver.ACTION_DOWNLOAD
                    putExtra(NotificationActionReceiver.EXTRA_ITEM_ID, item.id)
                    putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                    putExtra(NotificationActionReceiver.EXTRA_ITEM_NAME, item.name)
                    putExtra(NotificationActionReceiver.EXTRA_ITEM_MIME, item.mime)
                    putExtra(NotificationActionReceiver.EXTRA_ITEM_TYPE, item.type)
                    putExtra(NotificationActionReceiver.EXTRA_ITEM_SIZE, item.size)
                    putExtra(NotificationActionReceiver.EXTRA_SOURCE_URL, sourceUrl)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_relaydrop),
                    "下载",
                    downloadIntent
                ).build()
            )
        }

        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_relaydrop),
                "关闭",
                dismissIntent
            ).build()
        )

        manager.notify(notificationId, builder.build())
    }

    fun cancelNotification(context: Context, notificationId: Int) {
        if (notificationId != INCOMING_NOTIFICATION_ID) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        manager.cancel(notificationId)
    }

    fun cancelItem(context: Context, itemId: String) {
        if (itemId.isBlank()) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        val active = manager.activeNotifications.firstOrNull { it.id == INCOMING_NOTIFICATION_ID }
            ?: return
        if (active.notification.extras?.getString(EXTRA_CURRENT_ITEM_ID) == itemId) {
            manager.cancel(INCOMING_NOTIFICATION_ID)
        }
    }

    fun cancelAllIncoming(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        manager.cancel(INCOMING_NOTIFICATION_ID)
    }
}
