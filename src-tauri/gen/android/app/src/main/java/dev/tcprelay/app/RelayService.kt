package dev.tcprelay.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.Executors

class RelayService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var notifications: NotificationManager
    private val monitor = Runnable { monitorListener() }

    override fun onCreate() {
        super.onCreate()
        owner = this
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.relay_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (phase == "stopped") begin()
            STOP -> when (phase) {
                "stopped" -> stopSelf()
                "stopping" -> Unit
                else -> shutdown()
            }
            else -> if (phase == "stopped") stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        phase = "starting"
        failure = null
        try {
            val notice = notification(getString(R.string.relay_starting))
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notice)
            }
        } catch (error: Exception) {
            finish(error.message ?: "无法启动前台服务")
            return
        }

        worker.execute {
            val result = runCatching {
                val json = checkNotNull(RelayFiles.read(this)) { "监听配置为空" }
                RelayNative.start(json)?.let { error(it) }
                JSONObject(RelayNative.status()).getString("address")
            }
            main.post {
                if (owner !== this || phase != "starting") return@post
                result.fold(
                    onSuccess = { address ->
                        phase = "running"
                        notifications.notify(NOTIFICATION_ID, notification(getString(R.string.relay_listening, address)))
                        main.postDelayed(monitor, 2_000)
                    },
                    onFailure = { error -> finish(error.message ?: "监听启动失败") }
                )
            }
        }
    }

    private fun shutdown() {
        phase = "stopping"
        main.removeCallbacks(monitor)
        worker.execute {
            val error = runCatching { RelayNative.stop() }.exceptionOrNull()
            main.post {
                if (owner === this) finish(error?.message)
            }
        }
    }

    private fun monitorListener() {
        if (owner !== this || phase != "running") return
        worker.execute {
            val result = runCatching { JSONObject(RelayNative.status()) }
            main.post {
                if (owner !== this || phase != "running") return@post
                result.fold(
                    onSuccess = { state ->
                        if (state.getString("phase") == "running") {
                            main.postDelayed(monitor, 2_000)
                        } else {
                            finish(state.optString("error", "监听已中止"))
                        }
                    },
                    onFailure = { error -> finish(error.message ?: "监听已中止") }
                )
            }
        }
    }

    private fun finish(error: String?) {
        main.removeCallbacks(monitor)
        failure = error
        phase = "stopped"
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(message: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, RelayService::class.java).setAction(STOP), flags)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_forward)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_forward), getString(R.string.relay_stop), stop
            ).build())
            .build()
    }

    override fun onDestroy() {
        main.removeCallbacks(monitor)
        if (owner === this) {
            owner = null
            if (phase != "stopped") {
                phase = "stopped"
                worker.execute { runCatching { RelayNative.stop() } }
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val START = "dev.tcprelay.app.START"
        const val STOP = "dev.tcprelay.app.STOP"
        private const val CHANNEL = "relay"
        private const val NOTIFICATION_ID = 1
        private val worker = Executors.newSingleThreadExecutor()
        private var owner: RelayService? = null
        @Volatile private var phase = "stopped"
        @Volatile private var failure: String? = null

        fun status(): String {
            val current = phase
            if (current == "running") return RelayNative.status()
            return JSONObject()
                .put("phase", current)
                .put("address", JSONObject.NULL)
                .put("active", 0)
                .put("failures", 0)
                .put("error", failure ?: JSONObject.NULL)
                .toString()
        }
    }
}

internal object RelayNative {
    init {
        System.loadLibrary("tcp_relay_lib")
    }

    external fun start(json: String): String?
    external fun stop()
    external fun status(): String
}
