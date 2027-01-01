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
import com.almushrea.selfdev.env.EnvCapability
import com.almushrea.selfdev.env.EnvRouter
import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonObject
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.MiniJson
import com.almushrea.selfdev.security.AuditLog
import com.yugahashimoto.andcode.R
import com.yugahashimoto.andcode.data.connection.SecureSettingsRepository
import com.yugahashimoto.andcode.feature.usb.UsbCoreService
import java.io.File
import java.util.UUID

/**
 * Foreground service hosting the External Environment bridge: the native side of
 * AndCode reaching outside the PRoot guest (ADB devices, USB, LAN, SSH, Termux).
 *
 * Lifecycle: started/stopped explicitly by the user from External Access (never
 * auto-started). On start it binds the loopback [EnvHttpServer], writes the
 * per-run token file into the guest workspace, and posts an ongoing
 * notification.
 *
 * Autonomy model: the user opts in per capability (master switch + ADB/USB/
 * Network/SSH/Termux toggles, all default off). Once a capability is enabled the
 * guest agent executes its tools immediately — there is no per-call approval
 * prompt. Every call and refusal lands in the hash-chained audit log, and
 * flipping a toggle (or stopping this service) cuts access instantly.
 */
class ExternalEnvService : Service() {
    private var server: EnvHttpServer? = null
    private var tokenFile: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat(serviceNotification())

        val settings = SecureSettingsRepository(applicationContext)
        val audit = AuditLog(File(filesDir, "external-env/audit.log"))
        val router =
            EnvRouter(
                executor = AndroidEnvExecutor(applicationContext),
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
                audit = { event, detail ->
                    runCatching { audit.append("external-env", event, detail) }
                },
            )
        val token = UUID.randomUUID().toString()
        val httpServer = EnvHttpServer(router, token, EnvHttpServer.PORT)
        server = httpServer
        httpServer.start()
        writeTokenFile(token)
        runCatching { audit.append("external-env", "service.started", "loopback :${EnvHttpServer.PORT}") }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_STICKY

    override fun onDestroy() {
        // USB sessions belong to the bridge's lifetime: stop readers and close
        // connections so devices are never left claimed by a dead service.
        runCatching { UsbCoreService.closeAllSessions() }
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
                            "token" to JsonString(token),
                        ),
                    ),
                ),
                Charsets.UTF_8,
            )
        }
    }

    private fun openAppIntent(requestCode: Int): PendingIntent? {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        return PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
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
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "External Environment bridge",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows while the device bridge service is running"
            }
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "external_env"
        const val NOTIFICATION_ID = 4201

        /** Guest-visible token file (host path inside app-private runtime/workspace). */
        const val TOKEN_RELATIVE_PATH = "runtime/workspace/.and-code/external-env.json"

        fun startIntent(context: Context): Intent = Intent(context, ExternalEnvService::class.java)

        fun stopIntent(context: Context): Intent = Intent(context, ExternalEnvService::class.java)
    }
}
