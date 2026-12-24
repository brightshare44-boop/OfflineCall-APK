package com.offlinecall.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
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

class MainActivity : Activity(), CallService.Listener {

    companion object {
        private const val REQ_PERMS = 201
    }

    private lateinit var ui: UiHelper
    private lateinit var store: AppStore
    private val handler = Handler(Looper.getMainLooper())
    private var resumed = false
    private var tabIndex = 0
    private var btScanning = false
    private val scannedBt = linkedMapOf<String, BluetoothDevice>()

    private var chatMode = Transport.NONE
    private var chatPeerId = ""
    private var chatPeerName = ""
    private var chatBtDev: BluetoothDevice? = null

    private lateinit var tvTitleName: TextView
    private lateinit var tvSub: TextView
    private lateinit var idleBox: LinearLayout
    private lateinit var tabBtns: List<Button>
    private lateinit var tabViews: List<LinearLayout>

    private lateinit var wifiList: LinearLayout
    private lateinit var etIp: EditText
    private lateinit var btList: LinearLayout
    private lateinit var btnBtScan: Button
    private lateinit var tvChatTarget: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var chatList: LinearLayout
    private lateinit var etChat: EditText
    private lateinit var logList: LinearLayout

    private lateinit var callBox: LinearLayout
    private lateinit var tvCallStatus: TextView
    private lateinit var tvCallPeer: TextView
    private lateinit var tvCallTimer: TextView
    private lateinit var incRow: LinearLayout
    private lateinit var actRow: LinearLayout
    private lateinit var btnMute: Button
    private lateinit var btnSpk: Button
    private lateinit var btnEnd: Button

    private val btReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    val addr = try { dev.address } catch (_: Exception) { null } ?: return
                    if (dev.bondState != BluetoothDevice.BOND_BONDED) {
                        scannedBt[addr] = dev
                        if (tabIndex == 1) refreshBtTab()
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    btScanning = false
                    btnBtScan.text = "স্ক্যান"
                    if (tabIndex == 1) refreshBtTab()
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    if (tabIndex == 1) refreshBtTab()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        ui = UiHelper(this)
        store = AppStore(this)
        buildUi()
        ensurePerms()
        CallService.start(this)

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(btReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(btReceiver, filter)
        }
        startTicker()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        CallService.start(this)
        bindServiceIfReady()
        refreshAllUi()
    }

    override fun onPause() {
        resumed = false
        CallService.instance?.isUiVisible = false
        super.onPause()
    }

    override fun onDestroy() {
        try { unregisterReceiver(btReceiver) } catch (_: Exception) {}
        CallService.instance?.let {
            if (it.listener === this) it.listener = null
            it.isUiVisible = false
        }
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(req, perms, res)
        if (req == REQ_PERMS) refreshAllUi()
    }

    private fun bindServiceIfReady(): CallService? {
        val svc = CallService.instance ?: return null
        if (svc.listener !== this) svc.listener = this
        svc.isUiVisible = resumed
        return svc
    }

    // ==================== UI BUILD ====================

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(ui.dp(16), ui.dp(32), ui.dp(16), ui.dp(14))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        titleCol.addView(ui.txt("অফলাইন কল", 22f, "#FFFFFF", true))
        tvTitleName = ui.txt("নাম: " + store.getDisplayName(), 12f, "#38BDF8", true)
        titleCol.addView(tvTitleName)
        topRow.addView(titleCol)
        topRow.addView(ui.btn("নাম বদলান", "#1E293B", 10, 12f) { showNameDialog() })
        root.addView(topRow)

        tvSub = ui.txt("সেবা চালু হচ্ছে...", 12f, "#94A3B8").apply {
            setPadding(0, ui.dp(4), 0, ui.dp(12))
        }
        root.addView(tvSub)

        idleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = ui.bg("#1E293B", 14)
            setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(12) }
        }
        val labels = listOf("Wi-Fi", "ব্লুটুথ", "চ্যাট", "হিস্ট্রি")
        val btns = mutableListOf<Button>()
        labels.forEachIndexed { idx, label ->
            val b = ui.btn(label, if (idx == 0) "#0284C7" else "#1E293B", 10, 13f) { selectTab(idx) }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ui.dp(40), 1f)
            }
            btns.add(b)
            tabBar.addView(b)
        }
        tabBtns = btns
        idleBox.addView(tabBar)

        val tWifi = buildWifiTab()
        val tBt = buildBtTab()
        val tChat = buildChatTab()
        val tLog = buildLogTab()
        tabViews = listOf(tWifi, tBt, tChat, tLog)
        tabViews.forEachIndexed { idx, v ->
            v.visibility = if (idx == 0) View.VISIBLE else View.GONE
            idleBox.addView(v)
        }
        root.addView(idleBox)

        buildCallBox()
        root.addView(callBox)
        setContentView(root)
    }

    private fun buildWifiTab(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        box.addView(ui.txt("কাছাকাছি Wi-Fi / হটস্পট ডিভাইস", 14f, "#38BDF8", true).apply {
            setPadding(0, 0, 0, ui.dp(8))
        })
        wifiList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        scroll.addView(wifiList)
        box.addView(scroll)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.bg("#1E293B", 14, "#334155")
            setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8) }
        }
        card.addView(ui.txt("সরাসরি IP লিখে কল বা চ্যাট করুন", 12f, "#CBD5E1").apply {
            setPadding(0, 0, 0, ui.dp(6))
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etIp = ui.input("192.168.43.1").apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        row.addView(etIp)
        row.addView(ui.btn("চ্যাট", "#334155", 10, 12f) {
            val ip = etIp.text.toString().trim()
            if (ip.isEmpty()) toast("সঠিক IP লিখুন") else openChat(Transport.WIFI, ip, ip, null)
        }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(6) } })
        row.addView(ui.btn("কল", "#22C55E", 10, 12f) {
            val ip = etIp.text.toString().trim()
            if (ip.isEmpty()) toast("সঠিক IP লিখুন") else bindServiceIfReady()?.startWifiCall(ip, ip)
        }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(6) } })
        card.addView(row)
        box.addView(card)
        return box
    }

    private fun buildBtTab(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, ui.dp(8))
        }
        head.addView(ui.txt("ব্লুটুথ ডিভাইস", 14f, "#38BDF8", true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        btnBtScan = ui.btn("স্ক্যান", "#0284C7", 10, 12f) { toggleBtScan() }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = ui.dp(6) }
        }
        head.addView(btnBtScan)
        head.addView(ui.btn("সেটিংস", "#334155", 10, 12f) {
            try { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            catch (_: Exception) { toast("সেটিংস থেকে ব্লুটুথ খুলুন") }
        })
        box.addView(head)

        btList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        scroll.addView(btList)
        box.addView(scroll)
        return box
    }

    private fun buildChatTab(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, ui.dp(8))
        }
        tvChatTarget = ui.txt("প্রাপক বাছাই করা হয়নি", 13f, "#38BDF8", true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        head.addView(tvChatTarget)
        head.addView(ui.btn("মুছুন", "#334155", 10, 12f) {
            store.clearChats()
            refreshChatTab()
        })
        box.addView(head)

        chatList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chatScroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        chatScroll.addView(chatList)
        box.addView(chatScroll)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8) }
        }
        etChat = ui.input("অফলাইন মেসেজ লিখুন...").apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        row.addView(etChat)
        row.addView(ui.btn("পাঠান", "#0284C7", 10, 13f) { sendChatMessage() }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(8) }
        })
        box.addView(row)
        return box
    }

    private fun buildLogTab(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, ui.dp(8))
        }
        head.addView(ui.txt("কল হিস্ট্রি", 14f, "#38BDF8", true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        head.addView(ui.btn("সব মুছুন", "#334155", 10, 12f) {
            store.clearLogs()
            refreshLogTab()
        })
        box.addView(head)

        logList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        scroll.addView(logList)
        box.addView(scroll)
        return box
    }

    private fun buildCallBox() {
        callBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        tvCallStatus = ui.txt("কল করা হচ্ছে...", 16f, "#38BDF8").apply { gravity = Gravity.CENTER }
        tvCallPeer = ui.txt("", 26f, "#FFFFFF", true).apply {
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(10), 0, ui.dp(8))
        }
        tvCallTimer = ui.txt("00:00", 19f, "#94A3B8").apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, ui.dp(36))
        }
        callBox.addView(tvCallStatus)
        callBox.addView(tvCallPeer)
        callBox.addView(tvCallTimer)

        incRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        incRow.addView(ui.btn("রিসিভ করুন", "#22C55E", 14, 15f) {
            bindServiceIfReady()?.acceptCall()
        }.apply { layoutParams = LinearLayout.LayoutParams(ui.dp(140), ui.dp(56)).apply { rightMargin = ui.dp(14) } })
        incRow.addView(ui.btn("কাটুন", "#EF4444", 14, 15f) {
            bindServiceIfReady()?.rejectCall()
        }.apply { layoutParams = LinearLayout.LayoutParams(ui.dp(140), ui.dp(56)) })
        callBox.addView(incRow)

        actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(24) }
        }
        btnMute = ui.btn("মিউট: বন্ধ", "#334155", 12, 14f) {
            bindServiceIfReady()?.toggleMute()
            refreshCallBtns()
        }.apply { layoutParams = LinearLayout.LayoutParams(ui.dp(145), ui.dp(52)).apply { rightMargin = ui.dp(12) } }
        btnSpk = ui.btn("স্পিকার: বন্ধ", "#334155", 12, 14f) {
            bindServiceIfReady()?.toggleSpeaker()
            refreshCallBtns()
        }.apply { layoutParams = LinearLayout.LayoutParams(ui.dp(145), ui.dp(52)) }
        actRow.addView(btnMute)
        actRow.addView(btnSpk)
        callBox.addView(actRow)

        btnEnd = ui.btn("কল কাটুন", "#EF4444", 14, 15f) {
            bindServiceIfReady()?.endCall(true)
        }.apply { layoutParams = LinearLayout.LayoutParams(ui.dp(200), ui.dp(56)) }
        callBox.addView(btnEnd)
    }

    // ==================== ACTIONS & REFRESH ====================

    private fun selectTab(idx: Int) {
        tabIndex = idx
        tabBtns.forEachIndexed { i, b -> b.background = ui.bg(if (i == idx) "#0284C7" else "#1E293B", 10) }
        tabViews.forEachIndexed { i, v -> v.visibility = if (i == idx) View.VISIBLE else View.GONE }
        refreshActiveTab()
    }

    private fun openChat(mode: Transport, id: String, name: String, btDev: BluetoothDevice?) {
        chatMode = mode
        chatPeerId = id
        chatPeerName = name
        chatBtDev = btDev
        selectTab(2)
    }

    private fun sendChatMessage() {
        val text = etChat.text.toString().trim()
        if (text.isEmpty()) return
        val svc = bindServiceIfReady() ?: return
        if (chatMode == Transport.NONE) {
            val firstWifi = svc.wifiPeers.values.firstOrNull()
            if (firstWifi != null) {
                chatMode = Transport.WIFI; chatPeerId = firstWifi.ip; chatPeerName = firstWifi.name
            } else {
                toast("আগে Wi-Fi বা ব্লুটুথ ট্যাব থেকে কাউকে 'চ্যাট' চাপুন")
                return
            }
        }
        etChat.setText("")
        if (chatMode == Transport.WIFI) {
            svc.sendWifiChat(chatPeerId, chatPeerName, text)
        } else if (chatMode == Transport.BT) {
            val dev = chatBtDev
            if (dev != null) svc.sendBtChat(dev, chatPeerName, chatPeerId, text)
            else toast("ব্লুটুথ ট্যাব থেকে ডিভাইসটি আবার বাছাই করুন")
        }
    }

    @SuppressLint("MissingPermission")
    private fun toggleBtScan() {
        val svc = bindServiceIfReady() ?: return
        if (!hasScanPerm()) { ensurePerms(); toast("ব্লুটুথ স্ক্যানের অনুমতি দিন"); return }
        val adp = svc.btAdapter()
        if (adp == null || !adp.isEnabled) { toast("আগে ব্লুটুথ চালু করুন"); return }
        try {
            if (btScanning) {
                adp.cancelDiscovery()
                btScanning = false
                btnBtScan.text = "স্ক্যান"
            } else {
                scannedBt.clear()
                adp.cancelDiscovery()
                if (adp.startDiscovery()) {
                    btScanning = true
                    btnBtScan.text = "বন্ধ"
                    toast("আশপাশের ব্লুটুথ খোঁজা হচ্ছে...")
                }
            }
        } catch (_: Exception) {
            toast("স্ক্যান শুরু করা যায়নি")
        }
        refreshBtTab()
    }

    private fun showNameDialog() {
        val input = ui.input("আপনার নাম লিখুন").apply { setText(store.getDisplayName()) }
        AlertDialog.Builder(this)
            .setTitle("নিজের নাম সেট করুন")
            .setView(input)
            .setPositiveButton("সেভ") { _, _ ->
                store.setDisplayName(input.text.toString())
                tvTitleName.text = "নাম: " + store.getDisplayName()
                toast("নাম সেভ হয়েছে")
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun refreshAllUi() {
        val svc = bindServiceIfReady()
        val st = svc?.state ?: CallState.IDLE
        val ip = svc?.getLocalIps()?.firstOrNull() ?: "সংযুক্ত নয়"
        val btTxt = when {
            svc == null -> "..."
            !svc.hasBtPerm() -> "অনুমতি দিন"
            svc.btAdapter()?.isEnabled == true -> "চালু"
            else -> "বন্ধ"
        }
        val hsTxt = if (svc?.audio?.isHeadsetConnected() == true) " • হেডফোন" else ""
        tvSub.text = "IP: " + ip + "  •  ব্লুটুথ: " + btTxt + hsTxt

        if (st == CallState.IDLE) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            idleBox.visibility = View.VISIBLE
            callBox.visibility = View.GONE
            refreshActiveTab()
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            idleBox.visibility = View.GONE
            callBox.visibility = View.VISIBLE
            val mTxt = if (svc?.mode == Transport.BT) "ব্লুটুথ" else "Wi-Fi"
            tvCallPeer.text = svc?.peerName ?: ""
            tvCallStatus.text = when (st) {
                CallState.CALLING -> mTxt + " কল করা হচ্ছে..."
                CallState.RINGING -> "ইনকামিং " + mTxt + " কল"
                else -> "কথা চলছে (" + mTxt + hsTxt + ")"
            }
            if (st == CallState.CALLING) tvCallTimer.text = "রিং হচ্ছে..."
            if (st == CallState.RINGING) tvCallTimer.text = svc?.peerSub ?: ""
            incRow.visibility = if (st == CallState.RINGING) View.VISIBLE else View.GONE
            actRow.visibility = if (st == CallState.IN_CALL) View.VISIBLE else View.GONE
            btnEnd.visibility = if (st == CallState.RINGING) View.GONE else View.VISIBLE
            if (st == CallState.IN_CALL) refreshCallBtns()
        }
    }

    private fun refreshCallBtns() {
        val svc = CallService.instance ?: return
        val m = svc.muted.get()
        val s = svc.audio.speakerOn
        btnMute.text = if (m) "মিউট: চালু" else "মিউট: বন্ধ"
        btnMute.background = ui.bg(if (m) "#D97706" else "#334155", 12)
        btnSpk.text = if (s) "স্পিকার: চালু" else "স্পিকার: বন্ধ"
        btnSpk.background = ui.bg(if (s) "#0284C7" else "#334155", 12)
    }

    private fun refreshActiveTab() {
        when (tabIndex) {
            0 -> refreshWifiTab()
            1 -> refreshBtTab()
            2 -> refreshChatTab()
            else -> refreshLogTab()
        }
    }

    private fun refreshWifiTab() {
        val svc = bindServiceIfReady()
        wifiList.removeAllViews()
        if (svc == null) {
            wifiList.addView(ui.emptyCard("সেবা চালু হচ্ছে..."))
            return
        }
        val now = System.currentTimeMillis()
        val it = svc.wifiPeers.entries.iterator()
        while (it.hasNext()) if (now - it.next().value.lastSeen > 8000L) it.remove()
        if (svc.wifiPeers.isEmpty()) {
            wifiList.addView(ui.emptyCard("কোনো Wi-Fi ডিভাইস পাওয়া যায়নি।\nহটস্পট চালু করে অন্য ফোন কানেক্ট করুন এবং দুটিতে অ্যাপ চালু রাখুন।"))
            return
        }
        for (p in svc.wifiPeers.values) {
            wifiList.addView(
                ui.deviceCard(
                    name = p.name,
                    sub = p.ip,
                    onChat = { openChat(Transport.WIFI, p.ip, p.name, null) },
                    onPrimary = { svc.startWifiCall(p.ip, p.name) }
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshBtTab() {
        val svc = bindServiceIfReady()
        btList.removeAllViews()
        if (svc == null || !svc.hasBtPerm()) {
            btList.addView(ui.emptyCard("ব্লুটুথ ব্যবহারের জন্য অনুমতি দিন।"))
            return
        }
        val adp = svc.btAdapter()
        if (adp == null) { btList.addView(ui.emptyCard("এই ফোনে ব্লুটুথ নেই।")); return }
        if (!adp.isEnabled) { btList.addView(ui.emptyCard("ফোনের ব্লুটুথ বন্ধ আছে। আগে চালু করুন।")); return }

        val bonded = try { adp.bondedDevices } catch (_: Exception) { null }
        if (bonded.isNullOrEmpty()) {
            btList.addView(ui.emptyCard("কোনো Pair করা ডিভাইস নেই। উপরের 'স্ক্যান' বা 'সেটিংস' ব্যবহার করুন।"))
        } else {
            for (d in bonded) {
                val dn = try { d.name ?: "Unknown" } catch (_: Exception) { "Unknown" }
                val da = try { d.address ?: "" } catch (_: Exception) { "" }
                btList.addView(
                    ui.deviceCard(
                        name = dn,
                        sub = da,
                        onChat = { openChat(Transport.BT, da, dn, d) },
                        onPrimary = { svc.startBtCall(d, dn, da) }
                    )
                )
            }
        }
        if (scannedBt.isNotEmpty()) {
            btList.addView(ui.txt("নতুন পাওয়া ডিভাইস", 13f, "#FBBF24", true).apply {
                setPadding(0, ui.dp(10), 0, ui.dp(6))
            })
            for (d in scannedBt.values) {
                val dn = try { d.name ?: "Bluetooth Device" } catch (_: Exception) { "Bluetooth Device" }
                val da = try { d.address ?: "" } catch (_: Exception) { "" }
                btList.addView(
                    ui.deviceCard(name = dn, sub = da, primaryLabel = "Pair", primaryHex = "#0284C7") {
                        try { d.createBond(); toast(dn + " Pair অনুরোধ পাঠানো হয়েছে") }
                        catch (_: Exception) { toast("Pair করা যায়নি") }
                    }
                )
            }
        }
    }

        private fun refreshChatTab() {
        val mLabel = when (chatMode) {
            Transport.WIFI -> "Wi-Fi"
            Transport.BT -> "ব্লুটুথ"
            else -> ""
        }
        tvChatTarget.text = if (chatPeerId.isNotBlank()) "প্রাপক: " + chatPeerName + " (" + mLabel + ")"
        else "প্রাপক: Wi-Fi/ব্লুটুথ ট্যাব থেকে 'চ্যাট' চাপুন"

        chatList.removeAllViews()
        val msgs = store.getChats()
        if (msgs.isEmpty()) {
            chatList.addView(ui.emptyCard("এখনো কোনো অফলাইন মেসেজ নেই।"))
            return
        }
        for (m in msgs) chatList.addView(ui.chatBubble(m))
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    @SuppressLint("MissingPermission")
    private fun refreshLogTab() {
        logList.removeAllViews()
        val logs = store.getLogs()
        if (logs.isEmpty()) {
            logList.addView(ui.emptyCard("এখনো কোনো কল হিস্ট্রি নেই।"))
            return
        }
        val svc = bindServiceIfReady()
        for (entry in logs) {
            val recall: (() -> Unit)? = if (entry.peerAddr.isNotBlank() && svc != null) {
                {
                    if (entry.mode == "ব্লুটুথ") {
                        val dev = try { svc.btAdapter()?.bondedDevices?.firstOrNull { it.address == entry.peerAddr } } catch (_: Exception) { null }
                        if (dev != null) svc.startBtCall(dev, entry.peerName, entry.peerAddr)
                        else toast("ব্লুটুথ ডিভাইসটি পাওয়া যায়নি")
                    } else {
                        svc.startWifiCall(entry.peerAddr, entry.peerName)
                    }
                }
            } else null
            logList.addView(ui.logCard(entry, recall))
        }
    }

    private fun startTicker() {
        val r = object : Runnable {
            override fun run() {
                val svc = bindServiceIfReady()
                if (svc == null || svc.state == CallState.IDLE) {
                    refreshAllUi()
                } else if (svc.state == CallState.IN_CALL && svc.callStart > 0) {
                    val sec = ((System.currentTimeMillis() - svc.callStart) / 1000).coerceAtLeast(0)
                    tvCallTimer.text = AppStore.formatDuration(sec)
                }
                handler.postDelayed(this, 1000)
            }
        }
        handler.post(r)
    }

    private fun hasScanPerm(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensurePerms() {
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), REQ_PERMS)
    }

    override fun onStateChanged() = refreshAllUi()
    override fun onPeersChanged() { if (tabIndex == 0 && (CallService.instance?.state ?: CallState.IDLE) == CallState.IDLE) refreshWifiTab() }
    override fun onChatUpdated() { if (tabIndex == 2) refreshChatTab() }
    override fun onLogsUpdated() { if (tabIndex == 3) refreshLogTab() }
    override fun onToast(msg: String) = toast(msg)

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
// END_OF_FILE
