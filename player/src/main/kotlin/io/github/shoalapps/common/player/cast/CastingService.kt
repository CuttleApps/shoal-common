package io.github.shoalapps.common.player.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import io.github.shoalapps.common.player.R
import io.github.shoalapps.common.ui.AppLanguage
import kotlin.math.roundToInt

/**
 * Keeps the app going while a TV plays from it, with the usual controls in the notification and on the lock
 * screen. The phone's volume buttons change the TV's volume where the TV allows it.
 */
class CastingService : Service() {
    private lateinit var session: MediaSession
    private var awake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var loudness: VolumeProvider? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, AppLanguage.translate("Playing on a TV"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        session = MediaSession(this, "Casting").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = Casting.remote.play()
                override fun onPause() = Casting.remote.pause()
                override fun onStop() = Casting.leave()
                override fun onSeekTo(pos: Long) = Casting.remote.seekTo(pos)
            })
            isActive = true
        }
        // The TV fetches through the phone, so neither may doze off meanwhile.
        awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:casting").apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION")
        wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "casting")?.apply { setReferenceCounted(false) }
        front()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android wants the notification before anything else, even from a service about to stop.
        val shown = front()
        when (intent?.action) {
            TOGGLE -> Casting.remote.toggle()
            LEAVE -> Casting.leave()
        }
        if (!shown || !Casting.on) stopSelf() else show()
        return START_NOT_STICKY
    }

    private fun front() = runCatching {
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(ID, notification())
    }.isSuccess

    private fun show() {
        val remote = Casting.remote
        val video = Casting.video
        val going = remote.playing || remote.waiting
        // Paused, the TV asks for nothing, so the phone may rest.
        runCatching { if (going) { awake?.acquire(6 * 60 * 60 * 1000L); wifi?.acquire() } else { awake?.release(); wifi?.release() } }
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, video?.title.orEmpty())
            .putString(MediaMetadata.METADATA_KEY_ARTIST, video?.subtitle.orEmpty()).putLong(MediaMetadata.METADATA_KEY_DURATION, remote.durationMs.takeIf { it > 0 } ?: -1).build())
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or if (remote.durationMs > 0) PlaybackState.ACTION_SEEK_TO else 0)
            .setState(when { remote.playing -> PlaybackState.STATE_PLAYING; remote.waiting -> PlaybackState.STATE_BUFFERING; else -> PlaybackState.STATE_PAUSED }, remote.positionMs, if (remote.playing) 1f else 0f).build())
        val level = Casting.volume
        if (level != null) {
            val now = (level * STEPS).roundToInt()
            val known = loudness
            if (known == null) loudness = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, STEPS, now) {
                override fun onSetVolumeTo(volume: Int) { currentVolume = volume; Casting.changeVolume(volume.toFloat() / STEPS) }
                override fun onAdjustVolume(direction: Int) { if (direction != 0) onSetVolumeTo((currentVolume + direction).coerceIn(0, STEPS)) }
            }.also(session::setPlaybackToRemote) else if (known.currentVolume != now) known.currentVolume = now
        }
        getSystemService(NotificationManager::class.java).notify(ID, notification())
    }

    private fun notification(): Notification {
        fun press(what: String) = PendingIntent.getService(this, what.hashCode(), Intent(this, CastingService::class.java).setAction(what), PendingIntent.FLAG_IMMUTABLE)
        fun button(icon: Int, label: String, what: String) = Notification.Action.Builder(Icon.createWithResource(this, icon), AppLanguage.translate(label), press(what)).build()
        val going = Casting.remote.playing || Casting.remote.waiting
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_casting)
            .setContentTitle(Casting.video?.title ?: Casting.tv?.name.orEmpty())
            .setContentText(Casting.tv?.name)
            .setContentIntent(packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) })
            .setDeleteIntent(press(LEAVE))
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(if (going) button(android.R.drawable.ic_media_pause, "Pause", TOGGLE) else button(android.R.drawable.ic_media_play, "Play", TOGGLE))
            .addAction(button(android.R.drawable.ic_menu_close_clear_cancel, "Stop playing on the TV", LEAVE))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1))
            .build()
    }

    /** The app was swiped away: the TV can't fetch from it any more. */
    override fun onTaskRemoved(rootIntent: Intent?) = Casting.leave()

    override fun onDestroy() {
        running = null
        runCatching { awake?.release(); wifi?.release() }
        session.release()
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "casting"
        private const val ID = 7_431
        private const val STEPS = 20
        private const val TOGGLE = "io.github.shoalapps.common.CAST_TOGGLE"
        private const val LEAVE = "io.github.shoalapps.common.CAST_LEAVE"
        private var running: CastingService? = null

        // Refused if the app has just left the screen. The TV still plays, only without the notification.
        fun start(context: Context) { runCatching { context.startForegroundService(Intent(context, CastingService::class.java)) } }
        fun refresh() { running?.let { if (Casting.on) it.show() } }
        fun stop(context: Context) { if (running != null) context.stopService(Intent(context, CastingService::class.java)) }
    }
}
