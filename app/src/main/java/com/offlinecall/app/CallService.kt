package com.offlinecall.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioRecord
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class CallService : Service() {

    interface Listener {
        fun onStateChanged()
        fun onPeersChanged()
        fun onChatUpdated()
        fun onLogsUpdated()
        fun onToast(msg: String)
    }

    companion object {
        private const val SIG_PORT = 50505
        private const val AUD_PORT = 50506
        private const val BT_NAME = "OfflineCallBT"
        private val BT_UUID: UUID = UUID.fromString("8ce255c0-200a-11e0-ac64-0800200c9a66")
        private const val PKT_CTRL = 1
        private const val PKT_AUDIO = 2
        private const val CH_BG = "offline_bg"
        private const val CH_ALERT = "offline_alert"
        private const val ID_FG = 1
        private const val ID_INC = 2
        private const val ID_CHAT = 3

        @Volatile var instance: CallService? = null

        fun start(ctx: Context) {
            val i = Intent(ctx.applicationContext, CallService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (_: Exception) {}
        }
    }

    lateinit var store: AppStore
    lateinit var audio: AudioEngine
    private val ui = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(true)
    private val inCall = AtomicBoolean(false)
    val muted = AtomicBoolean(false)
    val wifiPeers = ConcurrentHashMap<String, WifiPeer>()

    @Volatile var listener: Listener? = null
    @Volatile var isUiVisible = false
    @Volatile var state = CallState.IDLE
    @Volatile var mode = Transport.NONE
    @Volatile var peerIp: String? = null
    @Volatile var peerName = ""
    @Volatile var peerSub = ""
    @Volatile var callStart = 0L
    @Volatile private var wasOutgoing = false
    @Volatile private var wasAnswered = false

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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = AppStore(this)
        audio = AudioEngine(this)
        createChannels()
        updateFgNotif(false)
        acquireMulticast()
        startWifiListener()
        startWifiPing()
        startBtServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "ACT_ACCEPT" -> { openUi(); acceptCall() }
            "ACT_REJECT" -> rejectCall()
            "ACT_END" -> endCall(true)
            "ACT_STOP" -> { stopSelf(); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        endCall(true)
        try { sigSock?.close() } catch (_: Exception) {}
        try { btServer?.close() } catch (_: Exception) {}
        try { mLock?.release() } catch (_: Exception) {}
        cancelNotif(ID_INC)
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CH_BG, "ব্যাকগ্রাউন্ড সেবা", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ALERT, "কল ও মেসেজ", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
        })
    }

    @Suppress("DEPRECATION")
    private fun notifBuilder(ch: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, ch)
        else Notification.Builder(this)

    private fun openPending(): PendingIntent {
        val i = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun actPending(act: String, code: Int): PendingIntent {
        val i = Intent(this, CallService::class.java).apply { action = act }
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun openUi() {
        try {
            startActivity(Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
        } catch (_: Exception) {}
    }

    private fun updateFgNotif(micActive: Boolean) {
        val text = when (state) {
            CallState.IN_CALL -> "কথা চলছে: $peerName"
            CallState.CALLING -> "কল করা হচ্ছে: $peerName"
            CallState.RINGING -> "ইনকামিং কল: $peerName"
            CallState.IDLE -> "চালু আছে (Wi-Fi ও ব্লুটুথ)"
        }
        val b = notifBuilder(CH_BG)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("অফলাইন কল")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPending())
        if (state == CallState.IN_CALL || state == CallState.CALLING) {
            b.addAction(Notification.Action.Builder(null, "কল কাটুন", actPending("ACT_END", 13)).build())
        }
        val n = b.build()
        try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    val t = if (micActive && hasMicPerm())
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    startForeground(ID_FG, n, t)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    startForeground(ID_FG, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(ID_FG, n)
            }
        } catch (_: Exception) {
            try { startForeground(ID_FG, n) } catch (_: Exception) {}
        }
    }

    private fun showIncomingNotif(name: String, mLabel: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val pi = openPending()
        val n = notifBuilder(CH_ALERT)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("ইনকামিং $mLabel কল")
            .setContentText(name)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .addAction(Notification.Action.Builder(null, "রিসিভ", actPending("ACT_ACCEPT", 11)).build())
            .addAction(Notification.Action.Builder(null, "কাটুন", actPending("ACT_REJECT", 12)).build())
            .build()
        try { nm.notify(ID_INC, n) } catch (_: Exception) {}
    }

    private fun showChatNotif(sender: String, text: String) {
        if (isUiVisible) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val n = notifBuilder(CH_ALERT)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(sender)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openPending())
            .build()
        try { nm.notify(ID_CHAT, n) } catch (_: Exception) {}
    }

    private fun cancelNotif(id: Int) {
        try { getSystemService(NotificationManager::class.java)?.cancel(id) } catch (_: Exception) {}
    }

    private fun notifyState() = ui.post { listener?.onStateChanged() }
    private fun notifyPeers() = ui.post { listener?.onPeersChanged() }
    private fun notifyChat() = ui.post { listener?.onChatUpdated() }
    private fun notifyLogs() = ui.post { listener?.onLogsUpdated() }
    private fun postToast(m: String) = ui.post { listener?.onToast(m) }

    // ==================== WI-FI ====================

    private fun startWifiPing() = Thread {
        while (running.get()) {
            try {
                if (state == CallState.IDLE) {
                    val data = "PING|${store.getDisplayName()}".toByteArray()
                    val s = DatagramSocket()
                    try {
                        s.broadcast = true
                        for (b in getBroadcasts()) {
                            try { s.send(DatagramPacket(data, data.size, b, SIG_PORT)) } catch (_: Exception) {}
                        }
                    } finally { s.close() }
                }
            } catch (_: Exception) {}
            try { Thread.sleep(2000) } catch (_: Exception) {}
        }
    }.start()

    private fun startWifiListener() = Thread {
        try {
            val s = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(SIG_PORT)) }
            sigSock = s
            val buf = ByteArray(2048)
            while (running.get()) {
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                val ip = pkt.address.hostAddress ?: continue
                if (ip in getLocalIps()) continue
                val parts = String(pkt.data, 0, pkt.length).trim().split("|", limit = 3)
                val cmd = parts[0]
                val p1 = parts.getOrElse(1) { ip }
                val p2 = parts.getOrElse(2) { "" }
                when (cmd) {
                    "PING" -> {
                        wifiPeers[ip] = WifiPeer(p1, ip, System.currentTimeMillis())
                        notifyPeers()
                    }
                    "MSG" -> if (p2.isNotBlank()) {
                        store.addChat(ChatMsg(ip, p1, p2, true, "Wi-Fi", System.currentTimeMillis()))
                        showChatNotif(p1, p2); notifyChat()
                    }
                    "CALL" -> if (state == CallState.IDLE) {
                        mode = Transport.WIFI; peerIp = ip; peerName = p1; peerSub = ip
                        wasOutgoing = false; wasAnswered = false; state = CallState.RINGING
                        audio.startRinging(); updateFgNotif(false); showIncomingNotif(p1, "Wi-Fi"); notifyState()
                    } else if (!(mode == Transport.WIFI && peerIp == ip)) sendWifiSig(ip, "BUSY")
                    "ACCEPT" -> if (state == CallState.CALLING && mode == Transport.WIFI && peerIp == ip) {
                        if (p1.isNotBlank()) peerName = p1; beginCall()
                    }
                    "REJECT", "BUSY", "BYE" -> if (mode == Transport.WIFI && peerIp == ip) {
                        endCall(false)
                        postToast(if (cmd == "BUSY") "ব্যস্ত আছে" else "কল শেষ হয়েছে")
                    }
                }
            }
        } catch (_: Exception) {}
    }.start()

    private fun sendWifiSig(ip: String, msg: String) = Thread {
        val s = try { DatagramSocket() } catch (_: Exception) { return@Thread }
        try {
            val d = msg.toByteArray()
            s.send(DatagramPacket(d, d.size, InetAddress.getByName(ip), SIG_PORT))
        } catch (_: Exception) {} finally { s.close() }
    }.start()

    fun sendWifiChat(ip: String, name: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        store.addChat(ChatMsg(ip, name, clean, false, "Wi-Fi", System.currentTimeMillis()))
        notifyChat()
        sendWifiSig(ip, "MSG|${store.getDisplayName()}\vert{}$clean")
    }

    fun startWifiCall(ip: String, name: String) {
        if (!hasMicPerm()) { postToast("মাইক্রোফোনের অনুমতি দিন"); return }
        if (state != CallState.IDLE) return
        mode = Transport.WIFI; peerIp = ip; peerName = name; peerSub = ip
        wasOutgoing = true; wasAnswered = false; state = CallState.CALLING
        audio.startRingback(); updateFgNotif(false); notifyState()
        Thread {
            var n = 0
            while (running.get() && state == CallState.CALLING && mode == Transport.WIFI && n < 15) {
                sendWifiSig(ip, "CALL|${store.getDisplayName()}"); n++
                try { Thread.sleep(1500) } catch (_: Exception) {}
            }
            if (state == CallState.CALLING && mode == Transport.WIFI) {
                endCall(true); postToast("উত্তর পাওয়া যায়নি")
            }
        }.start()
    }

    // ==================== BLUETOOTH ====================

    @SuppressLint("MissingPermission")
    private fun startBtServer() = Thread {
        while (running.get()) {
            try {
                val adp = btAdapter()
                if (!hasBtPerm() || adp == null || !adp.isEnabled) { Thread.sleep(2000); continue }
                val srv = adp.listenUsingRfcommWithServiceRecord(BT_NAME, BT_UUID)
                btServer = srv
                while (running.get() && adp.isEnabled) {
                    val inc = srv.accept() ?: break
                    Thread { handleIncomingBt(inc) }.start()
                }
            } catch (_: Exception) {} finally {
                try { btServer?.close() } catch (_: Exception) {}
                btServer = null
            }
            try { Thread.sleep(2000) } catch (_: Exception) {}
        }
    }.start()

    @SuppressLint("MissingPermission")
    private fun handleIncomingBt(sock: BluetoothSocket) {
        val fb = try { sock.remoteDevice?.name ?: "Bluetooth" } catch (_: Exception) { "Bluetooth" }
        
