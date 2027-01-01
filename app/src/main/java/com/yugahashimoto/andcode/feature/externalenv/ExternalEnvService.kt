package com.yugahashimoto.andcode.feature.externalenv

import android.app.Notification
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
import com.almushrea.selfdev.env.ConfirmationGate
import com.almushrea.selfdev.env.EnvCapability
import com.almushrea.selfdev.env.EnvRouter
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.security.AuditLog
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import java.io.File
import java.util.UUID

/**
 * Foreground service hosting the External Environment bridge: the native side of
 * AndCode reaching outside the PRoot guest (ADB devices, USB, LAN, SSH, Termux).
 *
 * Lifecycle: started/stopped explicitly by the user from External Access (never
 * auto-started). On start it binds the loopback [EnvHttpServer], writes the
 * per-run token file into the guest workspace, and posts an ongoing
 * notification. Dangerous tools route through [ConfirmationGate]: the service
 * posts a high-priority "Approval needed" notification with Approve/Deny
 * actions (delivered back here as service intents); timeout means denied.
 * Every decision and call lands in the hash-chained audit log.
 */
class ExternalEnvService : Service() {

    private var server: EnvHttpServer? = null
    private var gate: ConfirmationGate? = null
    private var tokenFile: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat(serviceNotification())

        val settings = SecureSettingsRepository(applicationContext)
        val audit = AuditLog(File(filesDir, "external-env/audit.log"))
        val confirmationGate = ConfirmationGate()
        gate = confirmationGate
        val router = EnvRouter(
            executor = AndroidEnvExecutor(applicationContext),
            gate = confirmationGate,
            isMasterEnabled = { settings.externalEnvEnabled },
            isCapabilityEnabled = { capability ->
                when (capability) {
                    EnvCapability.ADB -> settings.extEnvAdbEnabled
                    EnvCapability.USB -> settings.extEnvUsbEnabled
                    EnvCapability.NETWORK -> settings.extEnvNetworkEnabled
                    EnvCapability.SSH -> settings.extEnvSshEnabled
                    EnvCapability.TERMUX -> settings.extEnvTermuxEnabled
                }
            },
            onConfirmationNeeded = { tool, summary, requestId ->
                postConfirmationNotification(tool, summary, requestId)
            },
            audit = { event, detail ->
                runCatching { audit.append("external-env", event, detail) }
            }
        )
        val token = UUID.randomUUID().toString()
        val httpServer = EnvHttpServer(router, token, EnvHttpServer.PORT)
        server = httpServer
        httpServer.start()
        writeTokenFile(token)
        runCatching { audit.append("external-env", "service.started", "loopback :${EnvHttpServer.PORT}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestId = intent?.getStringExtra(EXTRA_REQUEST_ID)
        when (intent?.action) {
            ACTION_APPROVE -> requestId?.let {
                gate?.resolve(it, true)
                cancelConfirmation(it)
            }
            ACTION_DENY -> requestId?.let {
                gate?.resolve(it, false)
                cancelConfirmation(it)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        tokenFile?.let { runCatching { it.delete() } }
        super.onDestroy()
    }

    private fun writeTokenFile(token: String) {
        val file = File(filesDir, TOKEN_RELATIVE_PATH)
        tokenFile = file
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                MiniJson.stringify(
                    JsonObject(
                        mapOf(
                            "port" to JsonNumber(EnvHttpServer.PORT.toString()),
                            "token" to JsonString(token)
                        )
                    )
                ),
                Charsets.UTF_8
            )
        }
    }

    private fun confirmationNotificationId(requestId: String): Int =
        CONFIRM_NOTIFICATION_BASE + (requestId.hashCode() and 0x3FFF)

    private fun postConfirmationNotification(tool: String, summary: String, requestId: String) {
        val approveIntent = PendingIntent.getService(
            this,
            requestId.hashCode(),
            Intent(this, ExternalEnvService::class.java).apply {
                action = ACTION_APPROVE
                putExtra(EXTRA_REQUEST_ID, requestId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val denyIntent = PendingIntent.getService(
            this,
            requestId.hashCode() + 1,
            Intent(this, ExternalEnvService::class.java).apply {
                action = ACTION_DENY
                putExtra(EXTRA_REQUEST_ID, requestId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, APPROVAL_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Approval needed: $tool")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setAutoCancel(false)
            .setContentIntent(openAppIntent(requestId.hashCode() + 2))
            .addAction(0, "Approve", approveIntent)
            .addAction(0, "Deny", denyIntent)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(confirmationNotificationId(requestId), notification)
        }
    }

    private fun cancelConfirmation(requestId: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.cancel(confirmationNotificationId(requestId))
        }
    }

    private fun openAppIntent(requestCode: Int): PendingIntent? {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        return PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun serviceNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("External Environment bridge running")
            .setContentText("ADB · USB · Network · SSH · Termux tools for guest agents")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent(1))
            .build()

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "External Environment bridge",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows while the device bridge service is running"
        }
        manager.createNotificationChannel(channel)
        // Approvals ride a second, high-importance channel so they can alert.
        val approvals = NotificationChannel(
            APPROVAL_CHANNEL_ID,
            "External bridge approvals",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Approval requests for dangerous device operations"
        }
        manager.createNotificationChannel(approvals)
    }

    companion object {
        const val CHANNEL_ID = "external_env"
        const val APPROVAL_CHANNEL_ID = "external_env_approvals"
        const val NOTIFICATION_ID = 4201
        const val CONFIRM_NOTIFICATION_BASE = 4300

        const val ACTION_APPROVE = "com.yugahashimoto.andcode.externalenv.APPROVE"
        const val ACTION_DENY = "com.yugahashimoto.andcode.externalenv.DENY"
        const val EXTRA_REQUEST_ID = "request_id"

        /** Guest-visible token file (host path inside app-private runtime/workspace). */
        const val TOKEN_RELATIVE_PATH = "runtime/workspace/.and-code/external-env.json"

        fun startIntent(context: Context): Intent =
            Intent(context, ExternalEnvService::class.java)

        fun stopIntent(context: Context): Intent =
            Intent(context, ExternalEnvService::class.java)
    }
}
