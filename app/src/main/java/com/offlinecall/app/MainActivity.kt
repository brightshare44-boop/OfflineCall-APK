package com.offlinecall.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    companion object {
        private const val SIGNAL_PORT = 50505
        private const val AUDIO_PORT = 50506
        private const val SAMPLE_RATE = 16000
        private const val FRAME_BYTES = 640 // 20ms at 16kHz 16-bit mono
        private const val REQ_PERMISSIONS = 101

        private const val BT_APP_NAME = "OfflineCallBT"
        private val BT_UUID: UUID = UUID.fromString("8ce255c0-200a-11e0-ac64-0800200c9a66")

        private const val PKT_CTRL = 1
        private const val PKT_AUDIO = 2
    }

    private enum class CallState { IDLE, CALLING, RINGING, IN_CALL }
    private enum class Transport { NONE, WIFI, BLUETOOTH }

    private data class WifiPeer(val name: String, val ip: String, var lastSeen: Long)

    private val uiHandler = Handler(Looper.getMainLooper())
    private val isRunning = AtomicBoolean(true)
    private val isInCall = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)
    private var isSpeakerOn = false
    private var currentTab = Transport.WIFI

    @Volatile
    private var callState = CallState.IDLE
    @Volatile
    private var activeTransport = Transport.NONE
    @Volatile
    private var activePeerIp: String? = null
    @Volatile
    private var activePeerName: String = ""
    @Volatile
    private var activePeerSub: String = ""
    private var callStartTime = 0L

    private val wifiPeers = ConcurrentHashMap<String, WifiPeer>()
    private val myDeviceName = Build.MODEL ?: "Android"

    // Wi-Fi sockets & lock
    private var signalSocket: DatagramSocket? = null
    private var audioSendSocket: DatagramSocket? = null
    private var audioRecvSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    // Bluetooth sockets & audio
    private var btServerSocket: BluetoothServerSocket? = null
    @Volatile
    private var activeBtSocket: BluetoothSocket? = null
    @Volatile
    private var activeBtOut: DataOutputStream? = null
    private val btWriteLock = Any()
    private val btTrackLock = Any()
    private var btAudioTrack: AudioTrack? = null

    private var ringtone: Ringtone? = null

    // UI Elements
    private lateinit var tvSubtitle: TextView
    private lateinit var idleContainer: LinearLayout
    private lateinit var btnTabWifi: Button
    private lateinit var btnTabBt: Button
    private lateinit var wifiTabView: LinearLayout
    private lateinit var btTabView: LinearLayout
    private lateinit var wifiListContainer: LinearLayout
    private lateinit var btListContainer: LinearLayout
    private lateinit var etManualIp: EditText

    private lateinit var callContainer: LinearLayout
    private lateinit var tvCallStatus: TextView
    private lateinit var tvCallPeer: TextView
    private lateinit var tvCallTimer: TextView
    private lateinit var incomingButtonsRow: LinearLayout
    private lateinit var activeButtonsRow: LinearLayout
    private lateinit var btnMute: Button
    private lateinit var btnSpeaker: Button
    private lateinit var btnHangup: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        ensurePermissions()
        acquireMulticastLock()
        startWifiSignalListener()
        startWifiDiscoveryBroadcaster()
        startBluetoothServerLoop()
        startUiTicker()
    }

    override fun onResume() {
        super.onResume()
        if (callState == CallState.IDLE) {
            refreshCurrentTabUi()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            refreshCurrentTabUi()
        }
    }

    override fun onDestroy() {
        isRunning.set(false)
        endCallInternal(sendBye = true)
        try { signalSocket?.close() } catch (_: Exception) {}
        try { btServerSocket?.close() } catch (_: Exception) {}
        try { multicastLock?.release() } catch (_: Exception) {}
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ==================== UI ====================

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(18), dp(34), dp(18), dp(18))
        }

        val title = TextView(this).apply {
            text = "অফলাইন কল"
            textSize = 24f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(title)

        tvSubtitle = TextView(this).apply {
            text = "Wi-Fi ও ব্লুটুথ প্রস্তুত হচ্ছে..."
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(14))
        }
        root.addView(tvSubtitle)

        // --- IDLE CONTAINER ---
        idleContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        // Tab Row (Wi-Fi / Bluetooth)
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardBg("#1E293B", 14)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        btnTabWifi = makeButton("Wi-Fi / হটস্পট", "#0284C7").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(4) }
            setOnClickListener { switchTab(Transport.WIFI) }
        }
        btnTabBt = makeButton("ব্লুটুথ", "#1E293B").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(4) }
            setOnClickListener { switchTab(Transport.BLUETOOTH) }
        }
        tabRow.addView(btnTabWifi)
        tabRow.addView(btnTabBt)
        idleContainer.addView(tabRow)

        // --- WIFI TAB VIEW ---
        wifiTabView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        wifiTabView.addView(TextView(this).apply {
            text = "কাছাকাছি Wi-Fi ডিভাইস"
            textSize = 15f
            setTextColor(Color.parseColor("#38BDF8"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        })

        val wifiScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        wifiListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        wifiScroll.addView(wifiListContainer)
        wifiTabView.addView(wifiScroll)

        // Manual IP Box
        val manualCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#1E293B", 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        manualCard.addView(TextView(this).apply {
            text = "অথবা সরাসরি IP লিখে কল করুন"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, dp(6))
        })

        val manualRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etManualIp = EditText(this).apply {
            hint = "যেমন: 192.168.43.1"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            background = cardBg("#0F172A", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnManualCall = makeButton("কল", "#22C55E").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            setOnClickListener {
                val ip = etManualIp.text.toString().trim()
                if (ip.isEmpty()) toast("সঠিক IP লিখুন")
                else initiateWifiCall(ip, ip)
            }
        }
        manualRow.addView(etManualIp)
        manualRow.addView(btnManualCall)
        manualCard.addView(manualRow)
        wifiTabView.addView(manualCard)

        idleContainer.addView(wifiTabView)

        // --- BLUETOOTH TAB VIEW ---
        btTabView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        val btHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        btHeaderRow.addView(TextView(this).apply {
            text = "পেয়ার করা ব্লুটুথ ডিভাইস"
            textSize = 15f
            setTextColor(Color.parseColor("#38BDF8"))
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val btnBtSettings = makeButton("Pair সেটিংস", "#334155").apply {
            textSize = 12f
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                } catch (_: Exception) {
                    toast("ফোনের সেটিংস থেকে ব্লুটুথ চালু ও পেয়ার করুন")
                }
            }
        }
        btHeaderRow.addView(btnBtSettings)
        btTabView.addView(btHeaderRow)

        val btScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        btListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        btScroll.addView(btListContainer)
        btTabView.addView(btScroll)

        btTabView.addView(TextView(this).apply {
            text = "টিপস: ব্লুটুথে কল করার আগে দুটি ফোন ফোনের সেটিংস থেকে Pair করে নিন এবং দুটি ফোনেই এই অ্যাপ খোলা রাখুন।"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            background = cardBg("#1E293B", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })

        idleContainer.addView(btTabView)
        root.addView(idleContainer)

        // --- CALL SCREEN CONTAINER ---
        callContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        tvCallStatus = TextView(this).apply {
            text = "কল করা হচ্ছে..."
            textSize = 16f
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
        }
        callContainer.addView(tvCallStatus)

        tvCallPeer = TextView(this).apply {
            text = ""
            textSize = 26f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(8))
        }
        callContainer.addView(tvCallPeer)

        tvCallTimer = TextView(this).apply {
            text = "00:00"
            textSize = 19f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(36))
        }
        callContainer.addView(tvCallTimer)

        // Incoming Accept / Reject
        incomingButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val btnAccept = makeButton("রিসিভ করুন", "#22C55E").apply {
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(56)).apply { rightMargin = dp(14) }
            setOnClickListener { acceptIncomingCall() }
        }
        val btnReject = makeButton("কাটুন", "#EF4444").apply {
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(56))
            setOnClickListener { rejectIncomingCall() }
        }
        incomingButtonsRow.addView(btnAccept)
        incomingButtonsRow.addView(btnReject)
        callContainer.addView(incomingButtonsRow)

        // Active Controls (Mute / Speaker)
        activeButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(24) }
        }
        btnMute = makeButton("মিউট: বন্ধ", "#334155").apply {
            layoutParams = LinearLayout.LayoutParams(dp(145), dp(52)).apply { rightMargin = dp(12) }
            setOnClickListener { toggleMute() }
        }
        btnSpeaker = makeButton("স্পিকার: বন্ধ", "#334155").apply {
            layoutParams = LinearLayout.LayoutParams(dp(145), dp(52))
            setOnClickListener { toggleSpeaker() }
        }
        activeButtonsRow.addView(btnMute)
        activeButtonsRow.addView(btnSpeaker)
        callContainer.addView(activeButtonsRow)

        btnHangup = makeButton("কল কাটুন", "#EF4444").apply {
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(56))
            setOnClickListener { endCallInternal(sendBye = true) }
        }
        callContainer.addView(btnHangup)

        root.addView(callContainer)
        setContentView(root)
    }

    private fun switchTab(tab: Transport) {
        currentTab = tab
        if (tab == Transport.WIFI) {
            btnTabWifi.background = cardBg("#0284C7", 10)
            btnTabBt.background = cardBg("#1E293B", 10)
            wifiTabView.visibility = View.VISIBLE
            btTabView.visibility = View.GONE
        } else {
            btnTabWifi.background = cardBg("#1E293B", 10)
            btnTabBt.background = cardBg("#0284C7", 10)
            wifiTabView.visibility = View.GONE
            btTabView.visibility = View.VISIBLE
            if (!hasBtPermission()) ensurePermissions()
        }
        refreshCurrentTabUi()
    }

    private fun updateUiForState() {
        uiHandler.post {
            val modeLabel = if (activeTransport == Transport.BLUETOOTH) "ব্লুটুথ" else "Wi-Fi"
            when (callState) {
                CallState.IDLE -> {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    idleContainer.visibility = View.VISIBLE
                    callContainer.visibility = View.GONE
                    refreshCurrentTabUi()
                }
                CallState.CALLING -> {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    idleContainer.visibility = View.GONE
                    callContainer.visibility = View.VISIBLE
                    tvCallStatus.text = "$modeLabel কল করা হচ্ছে..."
                    tvCallPeer.text = activePeerName
                    tvCallTimer.text = "সংযোগের অপেক্ষায়"
                    incomingButtonsRow.visibility = View.GONE
                    activeButtonsRow.visibility = View.GONE
                    btnHangup.visibility = View.VISIBLE
                }
                CallState.RINGING -> {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    idleContainer.visibility = View.GONE
                    callContainer.visibility = View.VISIBLE
                    tvCallStatus.text = "ইনকামিং $modeLabel কল"
                    tvCallPeer.text = activePeerName
                    tvCallTimer.text = activePeerSub
                    incomingButtonsRow.visibility = View.VISIBLE
                    activeButtonsRow.visibility = View.GONE
                    btnHangup.visibility = View.GONE
                }
                CallState.IN_CALL -> {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    idleContainer.visibility = View.GONE
                    callContainer.visibility = View.VISIBLE
                    tvCallStatus.text = "কথা চলছে ($modeLabel)"
                    tvCallPeer.text = activePeerName
                    incomingButtonsRow.visibility = View.GONE
                    activeButtonsRow.visibility = View.VISIBLE
                    btnHangup.visibility = View.VISIBLE
                    refreshControlButtons()
                }
            }
        }
    }

    private fun refreshCurrentTabUi() {
        val primaryIp = getLocalIpAddresses().firstOrNull() ?: "সংযুক্ত নয়"
        val btStateText = when {
            !hasBtPermission() -> "অনুমতি দরকার"
            getBtAdapter()?.isEnabled == true -> "চালু"
            else -> "বন্ধ"
        }
        tvSubtitle.text = "IP: $primaryIp  •  ব্লুটুথ: $btStateTex
