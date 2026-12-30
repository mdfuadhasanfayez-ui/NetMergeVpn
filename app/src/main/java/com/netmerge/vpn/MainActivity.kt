package com.netmerge.vpn

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private var connected = false
    private lateinit var statusView: TextView
    private lateinit var actionButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#0B0F17"))
            setPadding(48, 96, 48, 64)
        }

        val title = TextView(this).apply {
            text = "NetMerge VPN"
            textSize = 28f
            setTextColor(Color.WHITE)
        }

        statusView = TextView(this).apply {
            text = "DISCONNECTED"
            textSize = 16f
            setTextColor(Color.parseColor("#F87171"))
            setPadding(0, 36, 0, 36)
        }

        actionButton = Button(this).apply {
            text = "Connect"
            setOnClickListener {
                if (!connected) prepareAndConnect() else disconnect()
            }
        }

        val info = TextView(this).apply {
            text = "Fresh VpnService build. Local TUN loop only until relay forwarding is added."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 48, 0, 0)
        }

        root.addView(title)
        root.addView(statusView)
        root.addView(actionButton)
        root.addView(info)
        setContentView(root)
    }

    private fun prepareAndConnect() {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_VPN)
        } else {
            startTunnelService()
        }
    }

    private fun startTunnelService() {
        startService(Intent(this, NetMergeVpnService::class.java))
        connected = true
        statusView.text = "CONNECTED (TUN STUB)"
        statusView.setTextColor(Color.parseColor("#4ADE80"))
        actionButton.text = "Disconnect"
    }

    private fun disconnect() {
        startService(Intent(this, NetMergeVpnService::class.java).apply {
            action = NetMergeVpnService.ACTION_STOP
        })
        connected = false
        statusView.text = "DISCONNECTED"
        statusView.setTextColor(Color.parseColor("#F87171"))
        actionButton.text = "Connect"
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN && resultCode == RESULT_OK) {
            startTunnelService()
        }
    }

    companion object {
        private const val REQ_VPN = 1001
    }
}
