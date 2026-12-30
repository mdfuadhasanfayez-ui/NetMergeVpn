package com.example.netmergevpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class BondMode { BOND_BOTH, WIFI_ONLY, CELL_ONLY }

data class VpnTelemetry(
    val running: Boolean = false,
    val status: String = "OFF",
    val wifiActive: Boolean = false,
    val cellActive: Boolean = false,
    val wifiTxBytes: Long = 0,
    val wifiRxBytes: Long = 0,
    val cellTxBytes: Long = 0,
    val cellRxBytes: Long = 0,
    val totalMbps: Double = 0.0,
    val lastLog: String = "Ready."
)

/**
 * Multi-path Android VpnService that captures device IP packets from a TUN interface
 * and stripes them across separate protected UDP sockets bound to Wi-Fi and Cellular.
 *
 * Frame header (10 bytes):
 *   [0..3] Magic "NMV1"
 *   [4]    Path ID (1 = Wi-Fi, 2 = Cellular)
 *   [5..8] Sequence number (big-endian uint32)
 *   [9]    Flags (0 = IP payload, 1 = keepalive)
 */
class NetMergeVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.netmergevpn.START"
        const val ACTION_STOP = "com.example.netmergevpn.STOP"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_MODE = "mode"

        private const val NOTIF_CHANNEL = "netmerge_vpn_channel"
        private const val NOTIF_ID = 1001
        private const val HEADER_SIZE = 10
        private val MAGIC = byteArrayOf('N'.code.toByte(), 'M'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
        private const val PATH_WIFI: Byte = 1
        private const val PATH_CELL: Byte = 2
        private const val FLAG_DATA: Byte = 0
        private const val FLAG_KEEPALIVE: Byte = 1

        private val _telemetry = MutableStateFlow(VpnTelemetry())
        val telemetry: StateFlow<VpnTelemetry> = _telemetry.asStateFlow()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var networkManager: DualNetworkManager
    private var vpnInterface: ParcelFileDescriptor? = null
    private var runnerJob: Job? = null

    private var wifiSocket: DatagramSocket? = null
    private var cellSocket: DatagramSocket? = null
    private var boundWifiNet: Network? = null
    private var boundCellNet: Network? = null

    private val seq = AtomicInteger(0)
    private val rrCounter = AtomicInteger(0)
    private val wifiTx = AtomicLong(0)
    private val wifiRx = AtomicLong(0)
    private val cellTx = AtomicLong(0)
    private val cellRx = AtomicLong(0)

    override fun onCreate() {
        super.onCreate()
        networkManager = DualNetworkManager(this)
        networkManager.start()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel("Tunnel stopped by user.")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST) ?: "203.0.113.10"
                val port = intent.getIntExtra(EXTRA_PORT, 51820)
                val modeName = intent.getStringExtra(EXTRA_MODE) ?: BondMode.BOND_BOTH.name
                val mode = runCatching { BondMode.valueOf(modeName) }.getOrDefault(BondMode.BOND_BOTH)
                startForeground(NOTIF_ID, buildNotification("Connecting to $host:$port…"))
                startTunnel(host, port, mode)
            }
        }
        return START_STICKY
    }

    private fun startTunnel(host: String, port: Int, mode: BondMode) {
        stopTunnel("Restarting tunnel…")
        wifiTx.set(0); wifiRx.set(0); cellTx.set(0); cellRx.set(0)

        runnerJob = scope.launch {
            try {
                updateTelemetry { it.copy(running = true, status = "CONNECTING", lastLog = "Resolving $host:$port…") }
                val serverAddr = InetAddress.getByName(host)

                val pfd = Builder()
                    .setSession("NetMerge VPN")
                    .setMtu(1400)
                    .addAddress("10.8.0.2", 24)
                    .addDnsServer("1.1.1.1")
                    .addDnsServer("8.8.8.8")
                    .addRoute("0.0.0.0", 0)
                    .establish()
                    ?: throw IllegalStateException("Android refused to establish VPN interface.")

                vpnInterface = pfd
                val tunIn = FileInputStream(pfd.fileDescriptor)
                val tunOut = FileOutputStream(pfd.fileDescriptor)

                updateTelemetry { it.copy(status = "BONDED", lastLog = "TUN up (10.8.0.2/24). Waiting for Wi-Fi / Cellular paths…") }

                // Refresh underlying sockets whenever Wi-Fi/Cellular networks come or go
                val netWatchJob = launch {
                    networkManager.state.collect { st ->
                        if (mode != BondMode.CELL_ONLY) {
                            syncSocket(st.wifiNetwork, isWifi = true, serverAddr, port, tunOut)
                        } else {
                            closeWifiSocket()
                        }
                        if (mode != BondMode.WIFI_ONLY) {
                            syncSocket(st.cellularNetwork, isWifi = false, serverAddr, port, tunOut)
                        } else {
                            closeCellSocket()
                        }
                        updateTelemetry {
                            it.copy(
                                wifiActive = wifiSocket != null,
                                cellActive = cellSocket != null
                            )
                        }
                    }
                }

                // Periodic keepalive so the relay server learns both NAT endpoints
                val keepaliveJob = launch {
                    while (isActive) {
                        wifiSocket?.let { sendFrame(it, serverAddr, port, PATH_WIFI, FLAG_KEEPALIVE, ByteArray(0), 0) }
                        cellSocket?.let { sendFrame(it, serverAddr, port, PATH_CELL, FLAG_KEEPALIVE, ByteArray(0), 0) }
                        delay(5_000)
                    }
                }

                // Live throughput meter
                val meterJob = launch {
                    var prevTotal = 0L
                    while (isActive) {
                        delay(1_000)
                        val totalNow = wifiTx.get() + wifiRx.get() + cellTx.get() + cellRx.get()
                        val deltaBytes = (totalNow - prevTotal).coerceAtLeast(0L)
                        prevTotal = totalNow
                        val mbps = (deltaBytes * 8.0) / 1_000_000.0
                        updateTelemetry {
                            it.copy(
                                wifiTxBytes = wifiTx.get(),
                                wifiRxBytes = wifiRx.get(),
                                cellTxBytes = cellTx.get(),
                                cellRxBytes = cellRx.get(),
                                totalMbps = mbps,
                                wifiActive = wifiSocket != null,
                                cellActive = cellSocket != null
                            )
                        }
                    }
                }

                // Outbound TX loop: read IP packets from TUN and stripe across available sockets
                val buf = ByteArray(2048)
                while (isActive) {
                    val len = tunIn.read(buf)
                    if (len <= 0) continue

                    val (sock, pathId) = chooseOutboundSocket(mode) ?: continue
                    sendFrame(sock, serverAddr, port, pathId, FLAG_DATA, buf, len)
                    if (pathId == PATH_WIFI) wifiTx.addAndGet(len.toLong())
                    else cellTx.addAndGet(len.toLong())
                }

                netWatchJob.cancel()
                keepaliveJob.cancel()
                meterJob.cancel()
            } catch (e: Exception) {
                updateTelemetry { it.copy(running = false, status = "OFF", lastLog = "Tunnel error: ${e.message}") }
            }
        }
    }

    private fun chooseOutboundSocket(mode: BondMode): Pair<DatagramSocket, Byte>? {
        val w = wifiSocket
        val c = cellSocket
        return when (mode) {
            BondMode.WIFI_ONLY -> w?.let { it to PATH_WIFI }
            BondMode.CELL_ONLY -> c?.let { it to PATH_CELL }
            BondMode.BOND_BOTH -> when {
                w != null && c != null -> {
                    if ((rrCounter.getAndIncrement() and 1) == 0) w to PATH_WIFI else c to PATH_CELL
                }
                w != null -> w to PATH_WIFI
                c != null -> c to PATH_CELL
                else -> null
            }
        }
    }

    private fun syncSocket(
        net: Network?,
        isWifi: Boolean,
        serverAddr: InetAddress,
        port: Int,
        tunOut: FileOutputStream
    ) {
        val currentNet = if (isWifi) boundWifiNet else boundCellNet
        if (net == currentNet) return

        if (isWifi) closeWifiSocket() else closeCellSocket()
        if (net == null) return

        try {
            val sock = DatagramSocket()
            if (!protect(sock)) {
                sock.close()
                return
            }
            net.bindSocket(sock)
            if (isWifi) {
                wifiSocket = sock
                boundWifiNet = net
            } else {
                cellSocket = sock
                boundCellNet = net
            }
            val label = if (isWifi) "Wi-Fi" else "Cellular"
            updateTelemetry { it.copy(lastLog = "$label UDP tunnel socket bound.") }

            // Start RX reader for this socket
            scope.launch {
                val recvBuf = ByteArray(2048)
                val pkt = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    while (isActive && !sock.isClosed) {
                        sock.receive(pkt)
                        if (pkt.length <= HEADER_SIZE) continue
                        if (!hasMagic(recvBuf)) continue
                        val flags = recvBuf[9]
                        if (flags == FLAG_KEEPALIVE) continue
                        val payloadLen = pkt.length - HEADER_SIZE
                        synchronized(tunOut) {
                            tunOut.write(recvBuf, HEADER_SIZE, payloadLen)
                        }
                        if (isWifi) wifiRx.addAndGet(payloadLen.toLong())
                        else cellRx.addAndGet(payloadLen.toLong())
                    }
                } catch (_: Exception) {
                    // Socket closed during network handoff or stop
                }
            }
            // Send immediate keepalive to register NAT mapping on server
            sendFrame(sock, serverAddr, port, if (isWifi) PATH_WIFI else PATH_CELL, FLAG_KEEPALIVE, ByteArray(0), 0)
        } catch (e: Exception) {
            updateTelemetry { it.copy(lastLog = "Failed binding socket: ${e.message}") }
        }
    }

    private fun sendFrame(
        socket: DatagramSocket,
        addr: InetAddress,
        port: Int,
        pathId: Byte,
        flags: Byte,
        payload: ByteArray,
        payloadLen: Int
    ) {
        try {
            val frame = ByteBuffer.allocate(HEADER_SIZE + payloadLen)
            frame.put(MAGIC)
            frame.put(pathId)
            frame.putInt(seq.getAndIncrement())
            frame.put(flags)
            if (payloadLen > 0) frame.put(payload, 0, payloadLen)
            val data = frame.array()
            socket.send(DatagramPacket(data, data.size, addr, port))
        } catch (_: Exception) { }
    }

    private fun hasMagic(buf: ByteArray): Boolean =
        buf[0] == MAGIC[0] && buf[1] == MAGIC[1] && buf[2] == MAGIC[2] && buf[3] == MAGIC[3]

    private fun closeWifiSocket() {
        try { wifiSocket?.close() } catch (_: Exception) { }
        wifiSocket = null
        boundWifiNet = null
    }

    private fun closeCellSocket() {
        try { cellSocket?.close() } catch (_: Exception) { }
        cellSocket = null
        boundCellNet = null
    }

    private fun stopTunnel(reason: String) {
        runnerJob?.cancel()
        runnerJob = null
        closeWifiSocket()
        closeCellSocket()
        try { vpnInterface?.close() } catch (_: Exception) { }
        vpnInterface = null
        updateTelemetry {
            it.copy(
                running = false,
                status = "OFF",
                wifiActive = false,
                cellActive = false,
                totalMbps = 0.0,
                lastLog = reason
            )
        }
    }

    private fun updateTelemetry(block: (VpnTelemetry) -> VpnTelemetry) {
        _telemetry.value = block(_telemetry.value)
    }

    override fun onRevoke() {
        stopTunnel("VPN permission revoked.")
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel("Service destroyed.")
        networkManager.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(NOTIF_CHANNEL, "NetMerge VPN", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIF_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("NetMerge VPN Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .build()
    }
}
