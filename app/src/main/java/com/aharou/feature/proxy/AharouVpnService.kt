package com.aharou.feature.proxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.aharou.R
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class AharouVpnService : VpnService() {
    @Inject lateinit var controller: ProxyController

    @Volatile internal var endReason: String? = null
        private set
    @Volatile private var startId = 0
    @Volatile private var attached = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        this.startId = startId
        if (intent?.action == DISCONNECT) {
            if (attached) end("") else stopSelf(startId)
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(REQUEST_ID)
        val promoted = runCatching {
            val channel = NotificationChannel(
                CHANNEL, getString(R.string.proxy_service_channel), NotificationManager.IMPORTANCE_LOW
            )
            checkNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(channel)
            promote(R.string.proxy_service_connecting)
        }.isSuccess || runCatching {
            promote(R.string.proxy_service_connecting, fallback = true)
        }.isSuccess
        if (!promoted) {
            controller.attach(id, null)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!attached) {
            endReason = null
            attached = true
            if (!controller.attach(id, this)) finishSession()
        }
        return START_NOT_STICKY
    }

    internal fun establishTunnel(scope: ProxyScope): ParcelFileDescriptor {
        check(endReason == null)
        val builder = Builder()
            .setSession(getString(R.string.proxy_service_title))
            .setMtu(1500)
            .setBlocking(false)
            .addAddress("172.19.0.1", 30)
            .addAddress("fdfe:dcba:9876::1", 126)
            .addDnsServer("172.19.0.2")
            .addDnsServer("fdfe:dcba:9876::2")
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
        scope.allowedApplication(packageName)?.let { builder.addAllowedApplication(it) }
        return checkNotNull(builder.establish())
    }

    internal fun showConnected(scope: ProxyScope, mode: RoutingMode) {
        promote(when {
            mode == RoutingMode.DIRECT -> R.string.vpn_direct_active
            scope == ProxyScope.APP -> R.string.proxy_service_app
            else -> R.string.proxy_service_device
        })
    }

    private fun promote(text: Int, fallback: Boolean = false) {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification(text, fallback), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    private fun notification(text: Int, fallback: Boolean): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(getString(R.string.proxy_service_title))
            .setContentText(getString(text))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (!fallback) {
            val disconnect = PendingIntent.getService(
                this, NOTIFICATION_ID,
                Intent(this, AharouVpnService::class.java).setAction(DISCONNECT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, getString(R.string.proxy_service_disconnect), disconnect)
        }
        return builder.build()
    }

    internal fun finishSession() {
        attached = false
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } finally {
            stopSelf(startId)
        }
    }

    override fun onRevoke() {
        end("NEEDS_PERMISSION")
    }

    override fun onDestroy() {
        if (attached) end("SERVICE_STOPPED")
        super.onDestroy()
    }

    private fun end(reason: String) {
        if (endReason == null) endReason = reason
        controller.ended(this)
    }

    internal companion object {
        const val REQUEST_ID = "request_id"
        private const val DISCONNECT = "com.aharou.proxy.DISCONNECT"
        private const val CHANNEL = "proxy-vpn"
        private const val NOTIFICATION_ID = 4712
    }
}

internal fun ProxyScope.allowedApplication(installedPackage: String): String? = when (this) {
    ProxyScope.APP -> installedPackage
    ProxyScope.DEVICE -> null
}
