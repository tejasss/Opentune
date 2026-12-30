package com.opentune.ui.together

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.opentune.data.DebugLog as Log
import com.opentune.data.together.Together
import com.opentune.i18n.Tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps the microphone through a room's call with the screen off or another app open: Android
 * gives an app in the background silence instead, so the others stopped hearing whoever locked
 * their phone. Runs only while in the call, with the notification Android asks for in exchange,
 * which mutes and leaves too.
 */
class RoomCallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MUTE -> Together.setCallMuted(!Together.callMuted.value)
            ACTION_LEAVE -> Together.endCall()
        }
        // Even when the call is over already: Android wants a service it started to show itself first.
        runCatching {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
        }.onFailure {
            // The call goes on, heard while the app is open, as it was without this.
            Log.w(TAG, "Couldn't keep the microphone for the call", it)
            stopSelf()
            return START_NOT_STICKY
        }
        if (watching == null) {
            watching = scope.launch {
                combine(Together.inCall, Together.callMuted, Together.room) { on, muted, room -> Triple(on, muted, room?.silenced == true) }.distinctUntilChanged().collect { (on, _, _) ->
                    if (on) getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification())
                    else {
                        ServiceCompat.stopForeground(this@RoomCallService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(): android.app.Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm?.getNotificationChannel(CHANNEL) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL, Tr.t("Room calls"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
        }
        val silenced = Together.room.value?.silenced == true
        val muted = Together.callMuted.value
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(com.opentune.core.R.drawable.ic_stat_opentune)
            .setContentTitle(Tr.t("In the room's call"))
            .setContentText(Tr.t(if (silenced || muted) "You're muted" else "Your microphone is on"))
            .setContentIntent(PendingIntent.getActivity(this, 0, com.opentune.data.AppHooks.openApp(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply { if (!silenced) addAction(0, Tr.t(if (muted) "Unmute" else "Mute"), press(ACTION_MUTE, 1)) }
            .addAction(0, Tr.t("Leave the call"), press(ACTION_LEAVE, 2))
            .build()
    }

    private fun press(action: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, RoomCallService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        private const val TAG = "RoomCall"
        private const val ACTION_MUTE = "com.opentune.action.ROOM_CALL_MUTE"
        private const val ACTION_LEAVE = "com.opentune.action.ROOM_CALL_LEAVE"
        private const val CHANNEL = "room_call"
        private const val NOTIFICATION_ID = 0x5EC1

        /** Starts it with each call. A call is joined from the room's screen, when Android allows it. */
        fun install(context: Context) {
            CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
                Together.inCall.collect { on ->
                    if (on) runCatching { ContextCompat.startForegroundService(context, Intent(context, RoomCallService::class.java)) }
                        .onFailure { Log.w(TAG, "Couldn't start the call's service", it) }
                }
            }
        }
    }
}
