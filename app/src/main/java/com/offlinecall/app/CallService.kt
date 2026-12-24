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
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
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
            CallState.IN_CALL -> "কথা চলছে: " + peerName
            CallState.CALLING -> "কল করা হচ্ছে: " + peerName
            CallState.RINGING -> "ইনকামিং কল: " + peerName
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
            .setContentTitle("ইনকামিং " + mLabel + " কল")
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

    private fun startWifiPing() = Thread {
        while (running.get()) {
            try {
                if (state == CallState.IDLE) {
                    val data = ("PING|" + store.getDisplayName()).toByteArray()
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
        sendWifiSig(ip, "MSG|" + store.getDisplayName() + "|" + clean)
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
                sendWifiSig(ip, "CALL|" + store.getDisplayName()); n++
                try { Thread.sleep(1500) } catch (_: Exception) {}
            }
            if (state == CallState.CALLING && mode == Transport.WIFI) {
                endCall(true); postToast("উত্তর পাওয়া যায়নি")
            }
        }.start()
    }
    // PART_1_END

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
        val addr = try { sock.remoteDevice?.address ?: "" } catch (_: Exception) { "" }
        try {
            val inp = DataInputStream(sock.inputStream)
            if (inp.readByte().toInt() != PKT_CTRL) { sock.close(); return }
            val parts = inp.readUTF().split("|", limit = 3)
            val cmd = parts[0]
            val p1 = parts.getOrElse(1) { fb }.ifBlank { fb }
            val p2 = parts.getOrElse(2) { "" }
            when (cmd) {
                "MSG" -> {
                    if (p2.isNotBlank()) {
                        store.addChat(ChatMsg(addr, p1, p2, true, "ব্লুটুথ", System.currentTimeMillis()))
                        showChatNotif(p1, p2); notifyChat()
                    }
                    try { sock.close() } catch (_: Exception) {}
                }
                "CALL" -> if (state != CallState.IDLE) {
                    try { DataOutputStream(sock.outputStream).apply { writeByte(PKT_CTRL); writeUTF("BUSY"); flush() } } catch (_: Exception) {}
                    try { sock.close() } catch (_: Exception) {}
                } else {
                    btSock = sock; btOut = DataOutputStream(sock.outputStream)
                    mode = Transport.BT; peerIp = null; peerName = p1; peerSub = addr
                    wasOutgoing = false; wasAnswered = false; state = CallState.RINGING
                    audio.startRinging(); updateFgNotif(false); showIncomingNotif(p1, "ব্লুটুথ"); notifyState()
                    readBtLoop(sock, inp, fb, addr)
                }
                else -> try { sock.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) { try { sock.close() } catch (_: Exception) {} }
    }

    @SuppressLint("MissingPermission")
    fun sendBtChat(dev: BluetoothDevice, name: String, addr: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        store.addChat(ChatMsg(addr, name, clean, false, "ব্লুটুথ", System.currentTimeMillis()))
        notifyChat()
        val payload = "MSG|" + store.getDisplayName() + "|" + clean
        if (state == CallState.IN_CALL && mode == Transport.BT && peerSub == addr && btOut != null) {
            sendBtCtrl(payload); return
        }
        Thread {
            var s: BluetoothSocket? = null
            try {
                s = dev.createRfcommSocketToServiceRecord(BT_UUID)
                s.connect()
                DataOutputStream(s.outputStream).apply { writeByte(PKT_CTRL); writeUTF(payload); flush() }
                Thread.sleep(150)
            } catch (_: Exception) {
                postToast("ব্লুটুথ মেসেজ পাঠানো যায়নি। অন্য ফোনে অ্যাপ চালু রাখুন।")
            } finally { try { s?.close() } catch (_: Exception) {} }
        }.start()
    }

    @SuppressLint("MissingPermission")
    fun startBtCall(dev: BluetoothDevice, name: String, addr: String) {
        if (!hasMicPerm() || !hasBtPerm()) { postToast("মাইক্রোফোন ও ব্লুটুথের অনুমতি দিন"); return }
        if (state != CallState.IDLE) return
        mode = Transport.BT; peerIp = null; peerName = name; peerSub = addr
        wasOutgoing = true; wasAnswered = false; state = CallState.CALLING
        updateFgNotif(false); notifyState()
        Thread {
            try {
                val s = dev.createRfcommSocketToServiceRecord(BT_UUID)
                s.connect()
                if (!running.get() || state != CallState.CALLING) { s.close(); return@Thread }
                btSock = s; btOut = DataOutputStream(s.outputStream)
                sendBtCtrl("CALL|" + store.getDisplayName())
                audio.startRingback()
                readBtLoop(s, DataInputStream(s.inputStream), name, addr)
            } catch (_: Exception) {
                if (mode == Transport.BT && state == CallState.CALLING) {
                    endCall(false); postToast("ব্লুটুথ কানেক্ট হয়নি। অন্য ফোনে অ্যাপ চালু রাখুন।")
                }
            }
        }.start()
    }

    private fun readBtLoop(sock: BluetoothSocket, inp: DataInputStream, fb: String, addr: String) {
        val buf = ByteArray(AudioEngine.FRAME_BYTES * 4)
        try {
            while (running.get() && btSock === sock) {
                when (inp.readByte().toInt()) {
                    PKT_CTRL -> {
                        val p = inp.readUTF().split("|", limit = 3)
                        val c = p[0]
                        val p1 = p.getOrElse(1) { fb }.ifBlank { fb }
                        val p2 = p.getOrElse(2) { "" }
                        when (c) {
                            "ACCEPT" -> if (state == CallState.CALLING && mode == Transport.BT) { peerName = p1; beginCall() }
                            "MSG" -> if (p2.isNotBlank()) {
                                store.addChat(ChatMsg(addr, p1, p2, true, "ব্লুটুথ", System.currentTimeMillis()))
                                showChatNotif(p1, p2); notifyChat()
                            }
                            "REJECT", "BUSY", "BYE" -> {
                                endCall(false); postToast(if (c == "BUSY") "ব্যস্ত আছে" else "কল শেষ হয়েছে")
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
                if (active) postToast("ব্লুটুথ সংযোগ বিচ্ছিন্ন")
            }
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun sendBtCtrl(msg: String) = Thread {
        synchronized(btWriteLock) {
            try { btOut?.apply { writeByte(PKT_CTRL); writeUTF(msg); flush() } } catch (_: Exception) {}
        }
    }.start()

    fun acceptCall() {
        if (state != CallState.RINGING) return
        if (!hasMicPerm()) { postToast("মাইক্রোফোনের অনুমতি দিন"); return }
        audio.stopAllAlerts(); cancelNotif(ID_INC)
        if (mode == Transport.WIFI) peerIp?.let { sendWifiSig(it, "ACCEPT|" + store.getDisplayName()); beginCall() }
        else if (mode == Transport.BT) { sendBtCtrl("ACCEPT|" + store.getDisplayName()); beginCall() }
    }

    fun rejectCall() {
        if (state != CallState.RINGING) return
        audio.stopAllAlerts(); cancelNotif(ID_INC)
        if (mode == Transport.WIFI) peerIp?.let { sendWifiSig(it, "REJECT") }
        else if (mode == Transport.BT) sendBtCtrl("REJECT")
        endCall(false)
    }

    private fun beginCall() {
        audio.stopAllAlerts(); cancelNotif(ID_INC)
        wasAnswered = true; callStart = System.currentTimeMillis()
        muted.set(false); state = CallState.IN_CALL
        updateFgNotif(true); notifyState()
        if (mode == Transport.WIFI) peerIp?.let { startWifiAudio(it) }
        else if (mode == Transport.BT) startBtAudio()
    }

    @Synchronized
    fun endCall(sendBye: Boolean) {
        val prev = state; val m = mode; val ip = peerIp
        val pName = peerName; val pSub = peerSub
        val dur = if (wasAnswered && callStart > 0) ((System.currentTimeMillis() - callStart) / 1000).coerceAtLeast(0) else 0L
        val logType = when {
            wasAnswered && wasOutgoing -> "আউটগোয়িং"
            wasAnswered -> "ইনকামিং"
            wasOutgoing -> "উত্তর নেই"
            else -> "মিসড কল"
        }
        val s = btSock; val o = btOut
        audio.stopAllAlerts(); cancelNotif(ID_INC); stopAudio()
        btSock = null; btOut = null
        mode = Transport.NONE; peerIp = null; peerName = ""; peerSub = ""
        wasOutgoing = false; wasAnswered = false; callStart = 0L
        state = CallState.IDLE
        updateFgNotif(false); notifyState()

        if (prev != CallState.IDLE && pName.isNotBlank()) {
            store.addLog(CallLogEntry(pName, pSub, if (m == Transport.BT) "ব্লুটুথ" else "Wi-Fi", logType, dur, System.currentTimeMillis()))
            notifyLogs()
        }
        if (sendBye && m == Transport.WIFI && ip != null) sendWifiSig(ip, "BYE")
        if (s != null) Thread {
            if (sendBye && m == Transport.BT) synchronized(btWriteLock) {
                try { o?.apply { writeByte(PKT_CTRL); writeUTF("BYE"); flush() } } catch (_: Exception) {}
            }
            try { s.close() } catch (_: Exception) {}
        }.start()
    }

    fun toggleMute(): Boolean {
        val v = !muted.get(); muted.set(v); return v
    }

    fun toggleSpeaker(): Boolean = audio.toggleSpeaker()

    @SuppressLint("MissingPermission")
    private fun startWifiAudio(ip: String) {
        stopAudio(); inCall.set(true); audio.setCallAudioMode(true)
        Thread {
            var rec: AudioRecord? = null
            var fx: Pair<AcousticEchoCanceler?, NoiseSuppressor?> = Pair(null, null)
            try {
                val rObj = audio.createRecorder()
                rec = rObj
                fx = audio.attachEffects(rObj.audioSessionId)
                val addr = InetAddress.getByName(ip)
                val s = DatagramSocket(); sendSock = s
                val buf = ByteArray(AudioEngine.FRAME_BYTES)
                rObj.startRecording()
                while (inCall.get() && running.get()) {
                    val r = rObj.read(buf, 0, buf.size)
                    if (r > 0 && !muted.get()) s.send(DatagramPacket(buf, r, addr, AUD_PORT))
                }
            } catch (_: Exception) {} finally {
                audio.releaseEffects(fx.first, fx.second)
                try { rec?.stop() } catch (_: Exception) {}; try { rec?.release() } catch (_: Exception) {}
                try { sendSock?.close() } catch (_: Exception) {}; sendSock = null
            }
        }.start()

        Thread {
            var trk: AudioTrack? = null
            try {
                val tObj = audio.createTrack()
                trk = tObj
                val s = DatagramSocket(null).apply { reuseAddress = true; soTimeout = 500; bind(InetSocketAddress(AUD_PORT)) }
                recvSock = s
                val buf = ByteArray(AudioEngine.FRAME_BYTES * 2)
                tObj.play()
                while (inCall.get() && running.get()) {
                    try {
                        val p = DatagramPacket(buf, buf.size); s.receive(p)
                        if (p.length > 0) tObj.write(p.data, 0, p.length)
                    } catch (_: SocketTimeoutException) {}
                }
            } catch (_: Exception) {} finally {
                try { trk?.stop() } catch (_: Exception) {}; try { trk?.release() } catch (_: Exception) {}
                try { recvSock?.close() } catch (_: Exception) {}; recvSock = null
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun startBtAudio() {
        stopAudio(); inCall.set(true); audio.setCallAudioMode(true)
        synchronized(btTrackLock) { btTrack = audio.createTrack().apply { play() } }
        Thread {
            var rec: AudioRecord? = null
            var fx: Pair<AcousticEchoCanceler?, NoiseSuppressor?> = Pair(null, null)
            try {
                val rObj = audio.createRecorder()
                rec = rObj
                fx = audio.attachEffects(rObj.audioSessionId)
                val buf = ByteArray(AudioEngine.FRAME_BYTES)
                rObj.startRecording()
                while (inCall.get() && running.get() && btSock != null) {
                    val r = rObj.read(buf, 0, buf.size)
                    if (r > 0 && !muted.get()) synchronized(btWriteLock) {
                        btOut?.apply { writeByte(PKT_AUDIO); writeShort(r); write(buf, 0, r); flush() }
                    }
                }
            } catch (_: Exception) {} finally {
                audio.releaseEffects(fx.first, fx.second)
                try { rec?.stop() } catch (_: Exception) {}; try { rec?.release() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun stopAudio() {
        inCall.set(false)
        try { sendSock?.close() } catch (_: Exception) {}
        try { recvSock?.close() } catch (_: Exception) {}
        synchronized(btTrackLock) {
            try { btTrack?.stop() } catch (_: Exception) {}; try { btTrack?.release() } catch (_: Exception) {}
            btTrack = null
        }
        audio.setCallAudioMode(false)
    }

    fun btAdapter(): BluetoothAdapter? = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    fun hasMicPerm() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    fun hasBtPerm() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun acquireMulticast() {
        try {
            val w = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            mLock = w.createMulticastLock("OfflineCallLock").apply { setReferenceCounted(true); acquire() }
        } catch (_: Exception) {}
    }

    fun getLocalIps(): List<String> {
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
}
// END_OF_FILE

