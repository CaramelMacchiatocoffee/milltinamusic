package com.blatant.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.util.Log

/**
 * Keeps the process alive while music plays and shows the media notification. Foreground
 * while playing; paused, the notification stays but can be swiped away, which stops it.
 */
class PlayerService : Service() {
    private val nm by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        running = this
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, L("Playback", "播放"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val p = MusicApp.of(this).player
        // Started with startForegroundService: foreground first, whatever comes next.
        foreground(build(p))
        when (intent?.action) {
            TOGGLE -> p.toggle()
            NEXT -> p.next()
            PREV -> p.prev()
            CLOSE -> {
                p.pause()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        refresh(p)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!MusicApp.of(this).player.playing) {
            // The process goes soon: the paused song's listen is sent now or never.
            MusicApp.of(this).player.endListen()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        running = null
        super.onDestroy()
    }

    private fun foreground(n: Notification) {
        try {
            startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (e: Exception) {
            // Not allowed from the background right now; the notification still shows.
            Log.w("music", "startForeground: $e")
            nm.notify(ID, n)
        }
    }

    fun refresh(p: Player) {
        if (p.current == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val n = build(p)
        if (p.playing) {
            foreground(n)
        } else {
            stopForeground(STOP_FOREGROUND_DETACH)
            nm.notify(ID, n)
        }
    }

    private fun action(icon: Int, title: String, what: String) = Notification.Action.Builder(
        Icon.createWithResource(this, icon), title, intent(what)
    ).build()

    private fun intent(what: String) = PendingIntent.getService(
        this, what.hashCode(), Intent(this, PlayerService::class.java).setAction(what),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun build(p: Player): Notification {
        val t = p.current
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(t?.get("name") as? String ?: "milltinamusic")
            .setContentText(t?.let { Player.artistsOf(it) } ?: "")
            .setLargeIcon(p.artwork)
            .setContentIntent(p.session.controller.sessionActivity)
            .setDeleteIntent(intent(CLOSE))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(p.playing)
            .setShowWhen(false)
            .addAction(action(R.drawable.ic_prev, L("Previous", "上一首"), PREV))
            .addAction(
                if (p.playing) action(R.drawable.ic_pause, L("Pause", "暂停"), TOGGLE) else action(R.drawable.ic_play, L("Play", "播放"), TOGGLE)
            )
            .addAction(action(R.drawable.ic_next, L("Next", "下一首"), NEXT))
            .setStyle(Notification.MediaStyle().setMediaSession(p.session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    companion object {
        private const val CHANNEL = "playback"
        private const val ID = 1
        private const val TOGGLE = "toggle"
        private const val NEXT = "next"
        private const val PREV = "prev"
        private const val CLOSE = "close"
        private var running: PlayerService? = null

        fun start(context: Context) {
            val s = running
            if (s != null) {
                s.refresh(MusicApp.of(context).player)
                return
            }
            try {
                context.startForegroundService(Intent(context, PlayerService::class.java))
            } catch (e: Exception) {
                Log.w("music", "start service: $e")
            }
        }

        fun update(context: Context) {
            running?.refresh(MusicApp.of(context).player)
        }
    }
}
