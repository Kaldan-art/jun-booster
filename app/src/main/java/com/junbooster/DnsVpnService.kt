
package com.junbooster

import android.net.VpnService
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.Build
import android.content.Context
import android.content.pm.ServiceInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import junbridge.Junbridge
import java.net.InetAddress

class DnsVpnService : VpnService() {

    companion object {
        const val ACTION_DISCONNECT =
            "com.junbooster.ACTION_DISCONNECT"
    }

    private var vpnInterface: ParcelFileDescriptor? = null
    private var sessionId: Long? = null

    @Volatile
    private var startupInProgress = false

    @Volatile
    private var serviceStopping = false

    private val lifecycleLock = Any()
    private var startupThread: Thread? = null

    private val dohUrl =
        "https://kali-dns-proxy.kaldanone2.workers.dev/c0d0c6f34c45020f5230e10d9980feef/dns-query"

    private val fakeDns = "10.10.0.1:53"
    private val workerHost = "kali-dns-proxy.kaldanone2.workers.dev"

    private val channelId = "jun_booster_vpn"
    private val notificationId = 1001

    private fun createVpnNotification(): Notification {

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "JUN BOOSTER VPN",
                NotificationManager.IMPORTANCE_LOW
            )

            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE)
                    as NotificationManager

            manager.createNotificationChannel(channel)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            Notification.Builder(this)
        }

        return builder
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("JUN BOOSTER")
            .setContentText("VPN service is running")
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        if (intent?.action == ACTION_DISCONNECT) {
            stopVpnResources()
            stopForeground(true)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        synchronized(lifecycleLock) {
            serviceStopping = false
        }

        try {
            val notification = createVpnNotification()

            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    notificationId,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                )
            } else {
                startForeground(notificationId, notification)
            }
        } catch (_: Exception) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val shouldStart = synchronized(lifecycleLock) {
            if (vpnInterface != null ||
                sessionId != null ||
                startupInProgress ||
                serviceStopping
            ) {
                false
            } else {
                startupInProgress = true
                true
            }
        }

        if (!shouldStart) return START_NOT_STICKY

        val worker = Thread({

            try {
                if (serviceStopping) return@Thread

                // Resolve the DoH server before establishing the VPN.
                val serverIPs = InetAddress
                    .getAllByName(workerHost)
                    .mapNotNull { it.hostAddress }
                    .distinct()

                if (serverIPs.isEmpty()) {
                    throw IllegalStateException(
                        "Could not resolve the DoH server"
                    )
                }

                if (serviceStopping) return@Thread

                val descriptor = Builder()
                    .setSession("JUN BOOSTER")
                    .addAddress("10.10.0.2", 32)
                    .addDnsServer("10.10.0.1")
                    .addRoute("0.0.0.0", 0)
                    .addDisallowedApplication(packageName)
                    .setMtu(1500)
                    .establish()
                    ?: throw IllegalStateException(
                        "Could not establish VPN interface"
                    )

                synchronized(lifecycleLock) {

                    if (serviceStopping) {
                        descriptor.close()
                        return@synchronized
                    }

                    vpnInterface = descriptor

                    // Start the official Intra Go tunnel.
                    sessionId = Junbridge.start(
                        descriptor.fd.toLong(),
                        fakeDns,
                        dohUrl,
                        serverIPs.joinToString(",")
                    )
                }

            } catch (e: Exception) {
                android.util.Log.e(
                    "JUN-BOOSTER",
                    "VPN startup failed",
                    e
                )

                stopVpnResources()
                stopForeground(true)
                stopSelf()

            } finally {
                synchronized(lifecycleLock) {
                    startupInProgress = false
                    startupThread = null
                }
            }

        }, "JUN-VPN-STARTUP")

        synchronized(lifecycleLock) {
            if (serviceStopping) {
                startupInProgress = false
                return START_NOT_STICKY
            }

            startupThread = worker
        }

        worker.start()

        return START_NOT_STICKY
    }

    private fun stopVpnResources() {

        val resources = synchronized(lifecycleLock) {

            serviceStopping = true
            startupThread?.interrupt()

            val oldSession = sessionId
            val oldInterface = vpnInterface

            sessionId = null
            vpnInterface = null

            oldSession to oldInterface
        }

        // Stop Intra before closing the TUN descriptor.
        resources.first?.let {
            try {
                Junbridge.stop(it)
            } catch (e: Exception) {
                android.util.Log.e(
                    "JUN-BOOSTER",
                    "Error stopping Intra session",
                    e
                )
            }
        }

        try {
            resources.second?.close()
        } catch (_: Exception) {
        }
    }

    override fun onRevoke() {
        stopVpnResources()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnResources()
        stopForeground(true)
        super.onDestroy()
    }
}
