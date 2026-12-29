package com.omnilink.android.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.gson.Gson
import com.omnilink.android.MainActivity
import com.omnilink.android.PairingData
import com.omnilink.android.PushNotificationMsg
import com.omnilink.android.R
import com.omnilink.android.crypto.NotificationCrypto
import com.omnilink.android.showAgentNotification
import kotlinx.coroutines.*
import okhttp3.*
import java.util.concurrent.TimeUnit
import kotlin.math.min

class NotificationService : Service() {

    companion object {
        private const val TAG = "OmniLinkNotifService"
        private const val FOREGROUND_NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "omnilink_service_channel"

        const val ACTION_START = "com.omnilink.android.service.ACTION_START"
        const val ACTION_STOP = "com.omnilink.android.service.ACTION_STOP"

        /** Generous to tolerate clock skew between PC and phone, short enough to limit replays. */
        private const val MAX_NOTIFICATION_AGE_SECS = 15 * 60L

        fun start(context: Context) {
            val intent = Intent(context, NotificationService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start NotificationService: ${e.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, NotificationService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop NotificationService: ${e.message}")
            }
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var isRunning = false
    private var currentWebSocket: WebSocket? = null
    private var okHttpClient: OkHttpClient? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START

        if (action == ACTION_STOP) {
            stopForegroundService()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences("omnilink_prefs", Context.MODE_PRIVATE)
        val savedPairing = prefs.getString("saved_pairing", null)
        if (savedPairing.isNullOrBlank()) {
            Log.i(TAG, "No saved pairing found. Stopping service.")
            stopForegroundService()
            return START_NOT_STICKY
        }

        val pairingData = try {
            Gson().fromJson(savedPairing, PairingData::class.java)
        } catch (e: Exception) {
            null
        }

        if (pairingData == null || pairingData.room.isBlank()) {
            stopForegroundService()
            return START_NOT_STICKY
        }

        startInForeground()

        if (!isRunning) {
            isRunning = true
            serviceScope.launch {
                runNotificationListener(pairingData)
            }
        }

        return START_STICKY
    }

    private fun startInForeground() {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("OmniLink Agent Alert Monitor")
            .setContentText("Listening for push alerts from your PC in background")
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    FOREGROUND_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                )
            } else {
                startForeground(FOREGROUND_NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error calling startForeground: ${e.message}")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "OmniLink Background Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps OmniLink connected to push notification hub in the background"
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    /**
     * Returns the notification only if it was sealed with our pairing token for our room and is
     * recent, so nobody who merely knows the room ID can push alerts (or replay old ones).
     */
    private fun openSealedNotification(text: String, data: PairingData): PushNotificationMsg? {
        val envelope = Gson().fromJson(text, SealedEnvelope::class.java) ?: return null
        val sealed = envelope.sealed ?: return null
        val token = data.auth_token.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val plain = NotificationCrypto.open(token, data.room, sealed) ?: return null
        val notif = Gson().fromJson(String(plain, Charsets.UTF_8), PushNotificationMsg::class.java) ?: return null
        val ageSecs = System.currentTimeMillis() / 1000 - (notif.timestamp ?: 0L)
        if (ageSecs > MAX_NOTIFICATION_AGE_SECS || ageSecs < -MAX_NOTIFICATION_AGE_SECS) return null
        return notif
    }

    private data class SealedEnvelope(val channel: String?, val v: Int?, val sealed: String?)

    private suspend fun runNotificationListener(data: PairingData) {
        val notifWsUrl = data.relay
            .replace("https://", "wss://")
            .replace("http://", "ws://") + "/v1/notifications/ws?channel=${data.room}"

        okHttpClient = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        var backoffMs = 2000L

        while (serviceScope.isActive && isRunning) {
            // Verify pairing is still present
            val prefs = getSharedPreferences("omnilink_prefs", Context.MODE_PRIVATE)
            if (prefs.getString("saved_pairing", null).isNullOrBlank()) {
                Log.i(TAG, "Pairing removed while running. Stopping.")
                break
            }

            val socketClosedDeferred = CompletableDeferred<Unit>()

            val request = Request.Builder().url(notifWsUrl).build()
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.i(TAG, "Connected to notification hub: ${data.room}")
                    backoffMs = 2000L
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val notif = openSealedNotification(text, data)
                        if (notif == null) {
                            Log.w(TAG, "Dropped notification that isn't sealed by the paired PC")
                            return
                        }
                        showAgentNotification(
                            context = applicationContext,
                            title = notif.title ?: "OmniLink AI Alert",
                            message = notif.message ?: "",
                            termId = notif.term_id ?: 0
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to parse notification JSON: ${e.message}")
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    socketClosedDeferred.complete(Unit)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    socketClosedDeferred.complete(Unit)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "Notification WebSocket failure: ${t.message}")
                    socketClosedDeferred.complete(Unit)
                }
            }

            try {
                currentWebSocket = okHttpClient?.newWebSocket(request, listener)
                socketClosedDeferred.await()
            } catch (e: Exception) {
                Log.w(TAG, "Error in notification connection loop: ${e.message}")
            }

            currentWebSocket = null

            if (serviceScope.isActive && isRunning) {
                Log.i(TAG, "Notification WS disconnected, retrying in ${backoffMs}ms...")
                delay(backoffMs)
                backoffMs = min(backoffMs * 2, 30_000L)
            }
        }

        stopForegroundService()
    }

    private fun stopForegroundService() {
        isRunning = false
        try {
            currentWebSocket?.close(1000, "Service stopping")
        } catch (_: Exception) {}
        currentWebSocket = null

        serviceScope.coroutineContext.cancelChildren()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopForegroundService()
        serviceScope.cancel()
    }
}
