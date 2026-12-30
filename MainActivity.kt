package com.example.netmergevpn

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.netmergevpn.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var lastRenderedLog = ""

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            launchVpnService()
        } else {
            appendLog("VPN permission denied.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.vpnToggleBtn.setOnClickListener {
            val running = NetMergeVpnService.telemetry.value.running
            if (running) {
                stopVpnService()
            } else {
                requestVpnAndStart()
            }
        }

        lifecycleScope.launch {
            NetMergeVpnService.telemetry.collect { t ->
                renderTelemetry(t)
            }
        }
    }

    private fun requestVpnAndStart() {
        val prep = VpnService.prepare(this)
        if (prep != null) {
            vpnPermissionLauncher.launch(prep)
        } else {
            launchVpnService()
        }
    }

    private fun selectedMode(): BondMode = when (binding.modeChipGroup.checkedChipId) {
        R.id.chipWifi -> BondMode.WIFI_ONLY
        R.id.chipCell -> BondMode.CELL_ONLY
        else -> BondMode.BOND_BOTH
    }

    private fun launchVpnService() {
        val host = binding.serverHostInput.text?.toString()?.trim().orEmpty()
        val port = binding.serverPortInput.text?.toString()?.toIntOrNull() ?: 51820
        if (host.isEmpty()) {
            appendLog("Enter a valid relay server IP or hostname.")
            return
        }
        val intent = Intent(this, NetMergeVpnService::class.java).apply {
            action = NetMergeVpnService.ACTION_START
            putExtra(NetMergeVpnService.EXTRA_HOST, host)
            putExtra(NetMergeVpnService.EXTRA_PORT, port)
            putExtra(NetMergeVpnService.EXTRA_MODE, selectedMode().name)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopVpnService() {
        val intent = Intent(this, NetMergeVpnService::class.java).apply {
            action = NetMergeVpnService.ACTION_STOP
        }
        startService(intent)
    }

    private fun renderTelemetry(t: VpnTelemetry) {
        binding.statusPill.text = t.status
        val color = when {
            t.running && t.wifiActive && t.cellActive -> Color.parseColor("#34D399")
            t.running -> Color.parseColor("#38BDF8")
            else -> Color.parseColor("#94A3B8")
        }
        binding.statusPill.setTextColor(color)

        binding.vpnToggleBtn.text = if (t.running) "STOP" else "CONNECT"
        binding.vpnToggleBtn.backgroundTintList = ColorStateList.valueOf(
            if (t.running) Color.parseColor("#34D399") else Color.parseColor("#38BDF8")
        )

        binding.totalSpeedText.text = String.format(Locale.US, "%.2f Mbps", t.totalMbps)
        binding.tunnelSubtitle.text = when {
            t.running && t.wifiActive && t.cellActive -> "Both Wi-Fi & Cellular paths bonded"
            t.running && t.wifiActive -> "Active on Wi-Fi (waiting for Cellular)"
            t.running && t.cellActive -> "Active on Cellular (waiting for Wi-Fi)"
            t.running -> "Waiting for network paths…"
            else -> "Tap Connect to bond Wi-Fi & Mobile Data"
        }

        binding.wifiStatusText.text = if (t.wifiActive) "Bonded" else "Idle"
        binding.cellStatusText.text = if (t.cellActive) "Bonded" else "Idle"

        binding.wifiStatsText.text = "↑ ${fmtBytes(t.wifiTxBytes)}  ↓ ${fmtBytes(t.wifiRxBytes)}"
        binding.cellStatsText.text = "↑ ${fmtBytes(t.cellTxBytes)}  ↓ ${fmtBytes(t.cellRxBytes)}"

        if (t.lastLog.isNotEmpty() && t.lastLog != lastRenderedLog) {
            lastRenderedLog = t.lastLog
            appendLog(t.lastLog)
        }
    }

    private fun fmtBytes(bytes: Long): String {
        return when {
            bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    private fun appendLog(line: String) {
        val prev = binding.logText.text?.toString().orEmpty()
        binding.logText.text = if (prev.length > 1600) "$line\n" else "$prev\n$line"
    }
}
