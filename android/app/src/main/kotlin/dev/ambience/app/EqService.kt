package dev.ambience.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.audiofx.AudioEffect
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the EQ engine alive while EQ is on: attaches to the global mix and to every
 * playback session players announce, and re-applies the band config whenever the
 * active output or settings change.
 */
class EqService : LifecycleService() {

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val session = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, AudioEffect.ERROR_BAD_VALUE)
            if (session == AudioEffect.ERROR_BAD_VALUE) return
            val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME)
            when (intent.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> graph.engine.attachSession(session, pkg)
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> graph.engine.detachSession(session)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification("Starting…"),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        ContextCompat.registerReceiver(
            this, sessionReceiver,
            IntentFilter().apply {
                addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        val engine = graph.engine
        engine.attachGlobal()
        lifecycleScope.launch {
            graph.applied.collectLatest { engine.apply(it) }
        }
        lifecycleScope.launch {
            graph.active.collectLatest { active ->
                val style = active.chain.layers.lastOrNull()?.name ?: "Flat"
                val corr = active.state.setupFor(active.device.key).let { s ->
                    val room = if (s.profileId != null && s.correctionEnabled) " · room ${(s.correctionStrength * 100).toInt()}%" else ""
                    val hasTone = active.chain.layers.any { it.name == "Tone correction" && it.enabled }
                    room + if (hasTone) " · tone ${(s.toneStrength * 100).toInt()}%" else ""
                }
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, notification("${active.device.name} · $style$corr"))
            }
        }
        lifecycleScope.launch {
            graph.repository.state.map { it.enabled }.distinctUntilChanged().collectLatest { if (!it) stopSelf() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_TURN_OFF) graph.repository.updateState { it.copy(enabled = false) }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(sessionReceiver)
        graph.engine.release()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Equalizer", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val off = PendingIntent.getService(
            this, 1, Intent(this, EqService::class.java).setAction(ACTION_TURN_OFF), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_eq)
            .setContentTitle("Ambience EQ on")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Turn off", off)
            .build()
    }

    companion object {
        private const val CHANNEL = "eq"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_TURN_OFF = "dev.ambience.action.TURN_OFF"

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, EqService::class.java))
    }
}
