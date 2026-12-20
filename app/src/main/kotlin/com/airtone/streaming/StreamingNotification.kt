package com.airtone.streaming

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.airtone.MainActivity
import com.airtone.R
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.ui.switcher.SwitchReceiverActivity

internal class StreamingNotification(private val context: Context) {
    private val channelId = "streaming"
    private var current: Notification? = null

    fun update(alive: List<SpeakerGroup.Member>) {
        val title = notificationTitle(alive.map { it.receiver.displayName })
        val status = notificationStatus(alive.map { it.stage })
        val shown = current?.extras
        if (shown?.getCharSequence(Notification.EXTRA_TITLE) == title &&
            shown.getCharSequence(Notification.EXTRA_TEXT) == status
        ) return
        notify(build(title, status))
    }

    fun sharing(seconds: Long?) {
        val status = if (seconds == null) "No audio captured. Tap Stop to end sharing."
            else "No audio captured. Sharing ends automatically."
        notify(build("Screen sharing active", status, seconds))
    }

    fun createChannel() {
        val channel = NotificationChannel(channelId, "Streaming", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while audio is being streamed to a receiver"
            setShowBadge(false)
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notify(notification: Notification) {
        current = notification
        repost()
    }

    fun repost() {
        val notification = current ?: return
        runCatching { context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification) }
    }

    /**
     * **Deliberately not `MediaStyle`.** The system ranks media cards behind
     * the app actually playing, the one being streamed from, so ours would sit
     * collapsed beneath it. A `MediaRoute2ProviderService` doesn't help either:
     * its routes never appear in another app's output picker. A plain ongoing
     * notification keeps Speakers and Stop visible.
     */
    fun build(
        title: String = "AirTone",
        status: String = notificationStatus(emptyList()),
        countdownSeconds: Long? = null,
    ): Notification {
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            context, 1,
            Intent(context, StreamingService::class.java).setAction(StreamingService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        // A notification tap is one of the few ways a background app may open a screen.
        val switch = PendingIntent.getActivity(
            context, 2,
            Intent(context, SwitchReceiverActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, channelId)
            .setContentTitle(title)
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_mark)
            .setColor(context.getColor(R.color.notification_accent))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Speakers", switch).build())
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .apply {
                if (countdownSeconds != null) {
                    setWhen(System.currentTimeMillis() + countdownSeconds * 1000)
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                }
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val NOTIFICATION_ID = 1

        /** Who the audio is going to: names while two fit, then a count of the rest. */
        internal fun notificationTitle(names: List<String>): String = when (names.size) {
            0 -> "AirTone"
            1 -> names[0]
            2 -> "${names[0]} and ${names[1]}"
            else -> "${names[0]} and ${names.size - 1} others"
        }

        internal fun notificationStatus(alive: List<Stage>): String {
            val streaming = alive.count { it is Stage.Streaming }
            return when {
                alive.size == 1 && alive[0] is Stage.Reconnecting -> "Reconnecting…"
                streaming == 0 -> "Connecting…"
                alive.size == 1 -> "Streaming"
                streaming == alive.size -> "Streaming to ${alive.size} speakers"
                else -> "Streaming to $streaming of ${alive.size} speakers"
            }
        }
    }
}
