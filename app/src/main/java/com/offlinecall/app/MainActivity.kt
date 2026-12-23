package com.offlinecall.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.*
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    companion object {
        private const val SIGNAL_PORT = 50505
        private const val AUDIO_PORT = 50506
        private const val SAMPLE_RATE = 16000
        private const val FRAME_BYTES = 640
        private const val REQ_PERMS = 101
        private const val BT_APP_NAME = "OfflineCallBT"
        private val BT_UUID: UUID = UUID.fromString("8ce255c0-200a-11e0-ac64-0800200c9a66")
        private const val PKT_CTRL = 1
        private const val PKT_AUDIO = 2
    }

    private enum class CallState { IDLE, CALLING, RINGING, IN_CALL }
    private enum class Mode { NONE, WIFI, BT }
    private data class WifiPeer(val name: String, val ip: String, var lastSeen: Long)

    private val ui = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(true)
    private val inCall = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private var speakerOn = false
    private var currentTab = Mode.WIFI

    @Volatile private var state = CallState.IDLE
    @Volatile private var mode = Mode.NONE
    @Volatile private var peerIp: String? = null
    @Volatile private var peerName = ""
    @Volatile private var peerSub = ""
    private var callStart = 0L

    private val wifiPeers = ConcurrentHashMap<String, WifiPeer>()
    private val myName = Build.MODEL ?: "Android"

    private var sigSock: DatagramSocket? = null
    private var sendSock: DatagramSocket? = null
    private var recvSock: DatagramSocket? = null
    private var mLock: WifiManager.MulticastLock? = null

    private var btServer: BluetoothServerSocket? = null
    @Volatile private var btSock: BluetoothSocket? = null
    @Volatile private var btOut: DataOutputStream? = null
    private val btWriteLock = Any()
    private val btTrackLock = Any()
    private var btTrack: AudioTrack? = null
    private var ringtone: Ringtone? = null

    private lateinit var tvSub: TextView
    private lateinit var idleBox: LinearLayout
    private lateinit var btnTabWifi: Button
    private lateinit var btnTabBt: Button
    private lateinit var wifiTab: LinearLayout
    private lateinit var btTab: LinearLayout
    private lateinit var wifiList: LinearLayout
    private lateinit var btList: LinearLayout
    private lateinit var etIp: EditText

    private lateinit var callBox: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var tvPeer: TextView
    private lateinit var tvTimer: TextView
    private lateinit var incRow: LinearLayout
    private lateinit var actRow: LinearLayout
    private lateinit var btnMute: Button
    private lateinit var btnSpk: Button
    private lateinit var btnEnd: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        ensurePerms()
        acquireMulticast()
        startWifiListener()
        startWifiPing()
        startBtServer()
        startTicker()
    }

    override fun onResume() {
        super.onResume()
        if (state == CallState.IDLE) refreshTab()
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        if (req == REQ_PERMS) refreshTab()
    }

    override fun onDestroy() {
        running.set(false)
        endCall(true)
        try { sigSock?.close() } catch (_: Exception) {}
        try { btServer?.close() } catch (_: Exception) {}
        try { mLock?.release() } catch (_: Exception) {}
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(18), dp(34), dp(18), dp(18))
        }
        root.addView(txt("অফলাইন কল", 24f, Color.WHITE, true))
        tvSub = txt("প্রস্তুত হচ্ছে...", 13f, Color.parseColor("#94A3B8")).apply {
            setPadding(0, dp(4), 0, dp(14))
        }
        root.addView(tvSub)

        idleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = bg("#1E293B", 14)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) }
        }
        btnTabWifi = btn("Wi-Fi / হটস্পট", "#0284C7") { switchTab(Mode.WIFI) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(4) }
        }
        btnTabBt = btn("ব্লুটুথ", "#1E293B") { switchTab(Mode.BT) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(4) }
        }
        tabRow.addView(btnTabWifi)
        tabRow.addView(btnTabBt)
        idleBox.addView(tabRow)

        wifiTab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        wifiTab.addView(txt("কাছাকাছি Wi-Fi ডিভাইস", 15f, Color.parseColor("#38BDF8"), true).apply {
            setPadding(0, 0, 0, dp(8))
        })
        wifiList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val wScroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        wScroll.addView(wifiList)
        wifiTab.addView(wScroll)

        val manCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg("#1E293B", 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        }
        manCard.addView(txt("সরাসরি IP লিখে কল করুন", 12f, Color.parseColor("#CBD5E1")).apply {
            setPadding(0, 0, 0, dp(6))
        })
        val manRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etIp = EditText(this).apply {
            hint = "192.168.43.1"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            background = bg("#0F172A", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        manRow.addView(etIp)
        manRow.addView(btn("কল", "#22C55E") {
            val ip = etIp.text.toString().trim()
            if (ip.isEmpty()) toast("সঠিক IP লিখুন") else startWifiCall(ip, ip)
        }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) } })
        manCard.addView(manRow)
        wifiTab.addView(manCard)
        idleBox.addView(wifiTab)

        btTab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val btHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        btHead.addView(txt("পেয়ার করা ব্লুটুথ ডিভাইস", 15f, Color.parseColor("#38BDF8"), true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        btHead.addView(btn("Pair সেটিংস", "#334155") {
            try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            catch (_: Exception) { toast("সেটিংস থেকে ব্লুটুথ Pair করুন") }
        }.apply { textSize = 12f })
        btTab.addView(btHead)

        btList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bScroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        bScroll.addView(btList)
        btTab.addView(bScroll)
        btTab.addView(txt("টিপস: কল করার আগে দুটি ফোন Pair করুন এবং দুটি ফোনে অ্যাপ খোলা রাখুন।", 12f, Color.parseColor("#94A3B8")).apply {
            background = bg("#1E293B", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) }
        })
        idleBox.addView(btTab)
        root.addView(idleBox)

        callBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        tvStatus = txt("কল করা হচ্ছে...", 16f, Color.parseColor("#38BDF8")).apply { gravity = Gravity.CENTER }
        tvPeer = txt("", 26f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(8))
        }
        tvTimer = txt("00:00", 19f, Color.parseColor("#94A3B8")).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(36))
        }
        callBox.addView(tvStatus)
        callBox.addView(tvPeer)
        callBox.addView(tvTimer)

        incRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        incRow.addView(btn("রিসিভ করুন", "#22C55E") { acceptCall() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(56)).apply { rightMargin = dp(14) }
        })
        incRow.addView(btn("কাটুন", "#EF4444") { rejectCall() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(56))
        })
        callBox.addView(incRow)

        actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(24) }
        }
        btnMute = btn("মিউট: বন্ধ", "#334155") { muted.set(!muted.get()); refreshBtns() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(145), dp(52)).apply { rightMargin = dp(12) }
        }
        btnSpk = btn("স্পিকার: বন্ধ", "#334155") { toggleSpeaker() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(145), dp(52))
        }
        actRow.addView(btnMute)
        actRow.addView(btnSpk)
        callBox.addView(actRow)

        btnEnd = btn("কল কাটুন", "#EF4444") { endCall(true) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(56))
        }
        callBox.addView(btnEnd)
        root.addView(callBox)
        setContentView(root)
    }

    private fun switchTab(tab: Mode) {
        currentTab = tab
        btnTabWifi.background = bg(if (tab == Mode.WIFI) "#0284C7" else "#1E293B", 10)
        btnTabBt.background = bg(if (tab == Mode.BT) "#0284C7" else "#1E293B", 10)
        wifiTab.visibility = if (tab == Mode.WIFI) View.VISIBLE else View.GONE
        btTab.visibility = if (tab == Mode.BT) View.VISIBLE else View.GONE
        if (tab == Mode.BT && !hasBtPerm()) ensurePerms()
        refreshTab()
    }

    private fun updateUi() = ui.post {
        val label = if (mode == Mode.BT) "ব্লুটুথ" else "Wi-Fi"
        if (state == CallState.IDLE) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            idleBox.visibility = View.VISIBLE
            callBox.visibility = View.GONE
            refreshTab()
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            idleBox.visibility = View.GONE
            callBox.visibility = View.VISIBLE
            tvPeer.text = peerName
            tvStatus.text = when (state) {
                CallState.CALLING -> "$label কল করা হচ্ছে..."
                CallState.RINGING -> "ইনকামিং $label কল"
                else -> "কথা চলছে ($label)"
            }
            if (state == CallState.CALLING) tvTimer.text = "সংযোগের অপেক্ষায়"
            if (state == CallState.RINGING) tvTimer.text = peerSub
            incRow.visibility = if (state == CallState.RINGING) View.VISIBLE else View.GONE
            actRow.visibility = if (state == CallState.IN_CALL) View.VISIBLE else View.GONE
            btnEnd.visibility = if (state == CallState.RINGING) View.GONE else View.VISIBLE
            if (state == CallState.IN_CALL) refreshBtns()
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshTab() {
        val ip = getLocalIps().firstOrNull() ?: "সংযুক্ত নয়"
        val btSt = when {
            !hasBtPerm() -> "অনুমতি দিন"
            btAdapter()?.isEnabled == true -> "চালু"
            else -> "বন্ধ"
        }
        tvSub.text = "IP: $ip  •  ব্লুটুথ: $btSt"

        if (currentTab == Mode.WIFI) {
            val now = System.currentTimeMillis()
            val it = wifiPeers.entries.iterator()
            while (it.hasNext()) if (now - it.next().value.lastSeen > 8000L) it.remove()
            wifiList.removeAllViews()
            if (wifiPeers.isEmpty()) {
                wifiList.addView(emptyCard("কোনো Wi-Fi ডিভাইস পাওয়া যায়নি।\nহটস্পট চালু করে অন্য ফোন কানেক্ট করুন ও দুটিতে অ্যাপ খুলুন।"))
            } else {
                for (p in wifiPeers.values) wifiList.addView(deviceRow(p.name, p.ip) { startWifiCall(p.ip, p.name) })
            }
        } else {
            btList.removeAllViews()
            val adp = btAdapter()
            when {
                !hasBtPerm() -> btList.addView(emptyCard("ব্লুটুথের অনুমতি দিন।"))
                adp == null -> btList.addView(emptyCard("এই ফোনে ব্লুটুথ নেই।"))
                !adp.isEnabled -> btList.addView(emptyCard("ব্লুটুথ বন্ধ আছে। আগে চালু করুন।"))
                else -> {
                    val bonded = try { adp.bondedDevices } catch (_: Exception) { null }
                    if (bonded.isNullOrEmpty()) {
                        btList.addView(emptyCard("কোনো Pair করা ডিভাইস নেই। 'Pair সেটিংস' থেকে আগে Pair করুন।"))
                    } else {
                        for (d in bonded) {
                            val dn = try { d.name ?: "Unknown" } catch (_: Exception) { "Unknown" }
                            val da = try { d.address ?: "" } catch (_: Exception) { "" }
                            btList.addView(deviceRow(dn, da) { startBtCall(d, dn, da) })
                        }
                    }
                }
            }
        }
    }

    private fun startTicker() {
        val r = object : Runnable {
            override fun run() {
                if (!running.get()) return
                if (state == CallState.IDLE) refreshTab()
                else if (state == CallState.IN_CALL) {
                    val sec = ((System.currentTimeMillis() - callStart) / 1000).coerceAtLeast(0)
                    tvTimer.text = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
                }
                ui.postDelayed(this, 1000)
            }
        }
        ui.post(r)
    }

    private fun startWifiPing() = Thread {
        while (running.get()) {
            try {
                if (state == CallState.IDLE) {
                    val data = "PING|$myName".toByteArray()
                    val s = DatagramSocket()
                    try {
                        s.broadcast = true
                        for (b in getBroadcasts()) {
                            try { s.send(DatagramPacket(data, data.size, b, SIGNAL_PORT)) } catch (_: Exception) {}
                        }
                    } finally { s.close() }
                }
            } catch (_: Exception) {}
            try { Thread.sleep(2000) } catch (_: Exception) {}
        }
    }.start()

    private fun startWifiListener() = Thread {
        try {
            val s = DatagramSocket(null).apply {
                reuseAddress = true; broadcast = true; bind(InetSocketAddress(SIGNAL_PORT))
            }
            sigSock = s
            val buf = ByteArray(1024)
            while (running.get()) {
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                val ip = pkt.address.hostAddress ?: continue
                if (ip in getLocalIps()) continue
                val parts = String(pkt.data, 0, pkt.length).trim().split("|", limit = 2)
                val cmd = parts[0]
                val extra = if (parts.size > 1) parts[1] else ip
                when (cmd) {
                    "PING" -> wifiPeers[ip] = WifiPeer(extra, ip, System.currentTimeMillis())
                    "CALL" -> if (state == CallState.IDLE) {
                        mode = Mode.WIFI; peerIp = ip; peerName = extra; peerSub = ip
                        state = CallState.RINGING; updateUi(); playRing()
                    } else if (!(mode == Mode.WIFI && peerIp == ip)) sendWifiSig(ip, "BUSY")
                    "ACCEPT" -> if (state == CallState.CALLING && mode == Mode.WIFI && peerIp == ip) {
                        if (extra.isNotBlank()) peerName = extra
                        beginCall()
                    }
                    "REJECT", "BUSY", "BYE" -> if (mode == Mode.WIFI && peerIp == ip) {
                        endCall(false)
                        ui.post { toast(if (cmd == "BUSY") "ব্যস্ত আছে" else "কল শেষ হয়েছে") }
                    }
                }
            }
        } catch (_: Exception) {}
    }.start()

    private fun sendWifiSig(ip: String, msg: String) = Thread {
        val s = try { DatagramSocket() } catch (_: Exception) { return@Thread }
        try {
            val d = msg.toByteArray()
            s.send(DatagramPacket(d, d.size, InetAddress.getByName(ip), SIGNAL_PORT))
        } catch (_: Exception) {} finally { s.close() }
    }.start()

    private fun startWifiCall(ip: String, name: String) {
        if (!hasMicPerm()) { ensurePerms(); toast("মাইক্রোফোনের অনুমতি দিন"); return }
        if (state != CallState.IDLE) return
        mode = Mode.WIFI; peerIp = ip; peerName = name; peerSub = ip
        state = CallState.CALLING; updateUi()
        Thread {
            var n = 0
            while (running.get() && state == CallState.CALLING && mode == Mode.WIFI && n < 15) {
                sendWifiSig(ip, "CALL|$myName"); n++
                try { Thread.sleep(1500) } catch (_: Exception) {}
            }
            if (state == CallState.CALLING && mode == Mode.WIFI) {
                endCall(true); ui.post { toast("উত্তর পাওয়া যায়নি") }
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun startBtServer() = Thread {
        while (running.get()) {
            try {
                val adp = btAdapter()
                if (!hasBtPerm() || adp == null || !adp.isEnabled) { Thread.sleep(2000); continue }
                val srv = adp.listenUsingRfcommWithServiceRecord(BT_APP_NAME, BT_UUID)
                btServer = srv
                while (running.get() && adp.isEnabled) {
                    val inc = srv.accept() ?: break
                    if  (state != CallState.IDLE) {
                        try {
                            val o = DataOutputStream(inc.outputStream)
                            o.writeByte(PKT_CTRL); o.writeUTF("BUSY"); o.flush()
                        } catch (_: Exception) {}
                        try { inc.close() } catch (_: Exception) {}
                    } else attachBt(inc)
                }
            } catch (_: Exception) {} finally {
                try { btServer?.close() } catch (_: Exception) {}
                btServer = null
            }
            try { Thread.sleep(2000) } catch (_: Exception) {}
        }
    }.start()

    @SuppressLint("MissingPermission")
    private fun startBtCall(dev: BluetoothDevice, name: String, addr: String) {
        if (!hasMicPerm() || !hasBtPerm()) { ensurePerms(); toast("মাইক্রোফোন ও ব্লুটুথের অনুমতি দিন"); return }
        if (state != CallState.IDLE) return
        mode = Mode.BT; peerIp = null; peerName = name; peerSub = addr
        state = CallState.CALLING; updateUi()
        Thread {
            try {
                val s = dev.createRfcommSocketToServiceRecord(BT_UUID)
                s.connect()
                if (!running.get() || state != CallState.CALLING) { s.close(); return@Thread }
                attachBt(s)
                sendBtCtrl("CALL|$myName")
            } catch (_: Exception) {
                if (mode == Mode.BT && state == CallState.CALLING) {
                    endCall(false)
                    ui.post { toast("ব্লুটুথ কানেক্ট হয়নি। অন্য ফোনে অ্যাপ খোলা রাখুন।") }
                }
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun attachBt(sock: BluetoothSocket) {
        btSock = sock
        btOut = DataOutputStream(sock.outputStream)
        Thread {
            val fbName = try { sock.remoteDevice?.name ?: "Bluetooth" } catch (_: Exception) { "Bluetooth" }
            val rAddr = try { sock.remoteDevice?.address ?: "" } catch (_: Exception) { "" }
            val buf = ByteArray(FRAME_BYTES * 4)
            try {
                val inp = DataInputStream(sock.inputStream)
                while (running.get() && btSock === sock) {
                    when (inp.readByte().toInt()) {
                        PKT_CTRL -> {
                            val p = inp.readUTF().split("|", limit = 2)
                            val c = p[0]
                            val ex = if (p.size > 1 && p[1].isNotBlank()) p[1] else fbName
                            when (c) {
                                "CALL" -> if (state == CallState.IDLE) {
                                    mode = Mode.BT; peerIp = null; peerName = ex; peerSub = rAddr
                                    state = CallState.RINGING; updateUi(); playRing()
                                }
                                "ACCEPT" -> if (state == CallState.CALLING && mode == Mode.BT) {
                                    peerName = ex; beginCall()
                                }
                                "REJECT", "BUSY", "BYE" -> {
                                    endCall(false)
                                    ui.post { toast(if (c == "BUSY") "ব্যস্ত আছে" else "কল শেষ হয়েছে") }
                                }
                            }
                        }
                        PKT_AUDIO -> {
                            val len = inp.readUnsignedShort()
                            if (len in 1..buf.size) {
                                inp.readFully(buf, 0, len)
                                synchronized(btTrackLock) { if (inCall.get()) btTrack?.write(buf, 0, len) }
                            } else break
                        }
                        else -> break
                    }
                }
            } catch (_: Exception) {} finally {
                if (btSock === sock) {
                    val active = state != CallState.IDLE
                    endCall(false)
                    if (active) ui.post { toast("ব্লুটুথ সংযোগ বিচ্ছিন্ন") }
                }
                try { sock.close() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun sendBtCtrl(msg: String) = Thread {
        synchronized(btWriteLock) {
            try { btOut?.apply { writeByte(PKT_CTRL); writeUTF(msg); flush() } } catch (_: Exception) {}
        }
    }.start()

    private fun acceptCall() {
        if (!hasMicPerm()) { ensurePerms(); toast("মাইক্রোফোনের অনুমতি দিন"); return }
        stopRing()
        if (mode == Mode.WIFI) peerIp?.let { sendWifiSig(it, "ACCEPT|$myName"); beginCall() }
        else if (mode == Mode.BT) { sendBtCtrl("ACCEPT|$myName"); beginCall() }
    }

    private fun rejectCall() {
        stopRing()
        if (mode == Mode.WIFI) peerIp?.let { sendWifiSig(it, "REJECT") }
        else if (mode == Mode.BT) sendBtCtrl("REJECT")
        endCall(false)
    }

    private fun beginCall() {
        stopRing()
        callStart = System.currentTimeMillis()
        muted.set(false); speakerOn = false
        state = CallState.IN_CALL; updateUi()
        if (mode == Mode.WIFI) peerIp?.let { startWifiAudio(it) }
        else if (mode == Mode.BT) startBtAudio()
    }

    @Synchronized
    private fun endCall(sendBye: Boolean) {
        val m = mode; val ip = peerIp
        val s = btSock; val o = btOut
        stopRing(); stopAudio()
        btSock = null; btOut = null
        mode = Mode.NONE; peerIp = null; peerName = ""; peerSub = ""
        state = CallState.IDLE; updateUi()

        if (sendBye && m == Mode.WIFI && ip != null) sendWifiSig(ip, "BYE")
        if (s != null) Thread {
            if (sendBye && m == Mode.BT) synchronized(btWriteLock) {
                try { o?.apply { writeByte(PKT_CTRL); writeUTF("BYE"); flush() } } catch (_: Exception) {}
            }
            try { s.close() } catch (_: Exception) {}
        }.start()
    }

        @SuppressLint("MissingPermission")
    private fun startWifiAudio(ip: String) {
        stopAudio(); inCall.set(true); setAudioMode(true)
        Thread {
            var rec: AudioRecord? = null; var aec: AcousticEchoCanceler? = null; var ns: NoiseSuppressor? = null
            try {
                rec = makeRecorder()
                if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                val addr = InetAddress.getByName(ip)
                val s = DatagramSocket(); sendSock = s
                val buf = ByteArray(FRAME_BYTES)
                rec.startRecording()
                while (inCall.get() && running.get()) {
                    val r = rec.read(buf, 0, buf.size)
                    if (r > 0 && !muted.get()) s.send(DatagramPacket(buf, r, addr, AUDIO_PORT))
                }
            } catch (_: Exception) {} finally {
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
                try { sendSock?.close() } catch (_: Exception) {}; sendSock = null
            }
        }.start()

        Thread {
            var trk: AudioTrack? = null
            try {
                trk = makeTrack()
                val s = DatagramSocket(null).apply { reuseAddress = true; soTimeout = 500; bind(InetSocketAddress(AUDIO_PORT)) }
                recvSock = s
                val buf = ByteArray(FRAME_BYTES * 2)
                trk.play()
                while (inCall.get() && running.get()) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        if (p.length > 0) trk.write(p.data, 0, p.length)
                    } catch (_: SocketTimeoutException) {}
                }
            } catch (_: Exception) {} finally {
                try { trk?.stop() } catch (_: Exception) {}
                try { trk?.release() } catch (_: Exception) {}
                try { recvSock?.close() } catch (_: Exception) {}; recvSock = null
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun startBtAudio() {
        stopAudio(); inCall.set(true); setAudioMode(true)
        synchronized(btTrackLock) { btTrack = makeTrack().apply { play() } }
        Thread {
            var rec: AudioRecord? = null; var aec: AcousticEchoCanceler? = null; var ns: NoiseSuppressor? = null
            try {
                rec = makeRecorder()
                if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                val buf = ByteArray(FRAME_BYTES)
                rec.startRecording()
                while (inCall.get() && running.get() && btSock != null) {
                    val r = rec.read(buf, 0, buf.size)
                    if (r > 0 && !muted.get()) synchronized(btWriteLock) {
                        btOut?.apply { writeByte(PKT_AUDIO); writeShort(r); write(buf, 0, r); flush() }
                    }
                }
            } catch (_: Exception) {} finally {
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun makeRecorder(): AudioRecord {
        val m = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(m, FRAME_BYTES * 4))
    }

    private fun makeTrack(): AudioTrack {
        val m = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(m, FRAME_BYTES * 4))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
    }

    private fun stopAudio() {
        inCall.set(false)
        try { sendSock?.close() } catch (_: Exception) {}
        try { recvSock?.close() } catch (_: Exception) {}
        synchronized(btTrackLock) {
            try { btTrack?.stop() } catch (_: Exception) {}
            try { btTrack?.release() } catch (_: Exception) {}
            btTrack = null
        }
        setAudioMode(false)
    }

    @Suppress("DEPRECATION")
    private fun setAudioMode(active: Boolean) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.mode = if (active) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
        am.isSpeakerphoneOn = if (active) speakerOn else false
    }

    @Suppress("DEPRECATION")
    private fun toggleSpeaker() {
        speakerOn = !speakerOn
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager).isSpeakerphoneOn = speakerOn
        refreshBtns()
    }

    private fun refreshBtns() {
        btnMute.text = if (muted.get()) "মিউট: চালু" else "মিউট: বন্ধ"
        btnMute.background = bg(if (muted.get()) "#D97706" else "#334155", 12)
        btnSpk.text = if (speakerOn) "স্পিকার: চালু" else "স্পিকার: বন্ধ"
        btnSpk.background = bg(if (speakerOn) "#0284C7" else "#334155", 12)
    }

    private fun btAdapter(): BluetoothAdapter? = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun playRing() = ui.post {
        try {
            ringtone = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
            ringtone?.play()
        } catch (_: Exception) {}
    }

    private fun stopRing() = ui.post {
        try { if (ringtone?.isPlaying == true) ringtone?.stop(); ringtone = null } catch (_: Exception) {}
    }

    private fun acquireMulticast() {
        try {
            val w = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            mLock = w.createMulticastLock("OfflineCallLock").apply { setReferenceCounted(true); acquire() }
        } catch (_: Exception) {}
    }

    private fun getLocalIps(): List<String> {
        val list = mutableListOf<String>()
        try {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return list
            while (ifs.hasMoreElements()) {
                val nif = ifs.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val ip = a.hostAddress ?: continue
                        if (nif.name.startsWith("wlan") || nif.name.startsWith("ap") || nif.name.startsWith("swlan")) list.add(0, ip)
                        else list.add(ip)
                    }
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun getBroadcasts(): List<InetAddress> {
        val set = linkedSetOf<InetAddress>()
        try {
            val ifs = NetworkInterface.getNetworkInterfaces()
            while (ifs != null && ifs.hasMoreElements()) {
                val nif = ifs.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) ia.broadcast?.let { set.add(it) }
            }
        } catch (_: Exception) {}
        try { set.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
        return set.toList()
    }

    private fun hasMicPerm() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun hasBtPerm() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun ensurePerms() {
        val need = mutableListOf<String>()
        if (!hasMicPerm()) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasBtPerm()) need.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), REQ_PERMS)
    }

    private fun deviceRow(name: String, sub: String, onCall: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = bg("#1E293B", 14); setPadding(dp(14), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        col.addView(txt(name, 15f, Color.WHITE, true))
        col.addView(txt(sub, 12f, Color.parseColor("#94A3B8")))
        row.addView(col)
        row.addView(btn("কল করুন", "#22C55E", onCall))
        return row
    }

    private fun emptyCard(msg: String) = txt(msg, 14f, Color.parseColor("#94A3B8")).apply {
        background = bg("#1E293B", 14); setPadding(dp(16), dp(18), dp(16), dp(18))
    }

    private fun txt(t: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = sp; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun btn(t: String, hex: String, click: () -> Unit) = Button(this).apply {
        text = t; setTextColor(Color.WHITE); textSize = 14f; isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD; background = bg(hex, 12)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { click() }
    }

    private fun bg(hex: String, r: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE; cornerRadius = dp(r).toFloat(); setColor(Color.parseColor(hex))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
// END_OF_FILE
