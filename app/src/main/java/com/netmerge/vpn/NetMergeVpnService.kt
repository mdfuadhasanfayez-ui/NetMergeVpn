package com.netmerge.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean

class NetMergeVpnService : VpnService() {
    private var tunFd: ParcelFileDescriptor? = null
    private var worker: Thread? = null
    private val running = AtomicBoolean(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTunnel()
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundNotice()
        startTunnel()
        return START_STICKY
    }

    private fun startForegroundNotice() {
        val channelId = "netmerge_vpn_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(channelId, "NetMerge VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle("NetMerge VPN")
            .setContentText("TUN interface active (stub sink)")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()

        startForeground(1, notification)
    }

    private fun startTunnel() {
        if (running.getAndSet(true)) return

        val pfd = Builder()
            .setSession("NetMerge VPN")
            .addAddress("10.66.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
            .setMtu(1380)
            .establish()

        if (pfd == null) {
            running.set(false)
            stopSelf()
            return
        }

        tunFd = pfd
        worker = Thread({
            val input = FileInputStream(pfd.fileDescriptor)
            val buf = ByteArray(32767)
            try {
                while (running.get()) {
                    if (input.read(buf) < 0) break
                }
            } catch (_: Exception) {
            }
        }, "NetMerge-TUN-Loop").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopTunnel() {
        running.set(false)
        worker?.interrupt()
        worker = null
        try { tunFd?.close() } catch (_: Exception) {}
        tunFd = null
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.netmerge.vpn.ACTION_STOP"
    }
}
