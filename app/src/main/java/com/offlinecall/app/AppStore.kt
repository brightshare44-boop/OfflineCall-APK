package com.offlinecall.app

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Transport { NONE, WIFI, BT }
enum class CallState { IDLE, CALLING, RINGING, IN_CALL }

data class WifiPeer(val name: String, val ip: String, var lastSeen: Long)

data class ChatMsg(
    val peerId: String,
    val peerName: String,
    val text: String,
    val incoming: Boolean,
    val mode: String,
    val time: Long
)

data class CallLogEntry(
    val peerName: String,
    val peerAddr: String,
    val mode: String,
    val type: String,
    val durationSec: Long,
    val time: Long
)

class AppStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("offline_call_store", Context.MODE_PRIVATE)

    @Synchronized
    fun getDisplayName(): String {
        val saved = prefs.getString("display_name", "")?.trim()
        return if (!saved.isNullOrEmpty()) saved else (Build.MODEL ?: "Android")
    }

    @Synchronized
    fun setDisplayName(name: String) {
        val clean = name.trim().replace("|", " ").take(24)
        prefs.edit().putString("display_name", clean).apply()
    }

    @Synchronized
    fun getChats(): List<ChatMsg> {
        val raw = prefs.getString("chats_json", "[]") ?: "[]"
        val list = mutableListOf<ChatMsg>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    ChatMsg(
                        peerId = o.optString("pid"),
                        peerName = o.optString("pn"),
                        text = o.optString("txt"),
                        incoming = o.optBoolean("inc"),
                        mode = o.optString("m", "Wi-Fi"),
                        time = o.optLong("t")
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }

    @Synchronized
    fun addChat(msg: ChatMsg) {
        val list = getChats().toMutableList()
        list.add(msg)
        val trimmed = if (list.size > 100) list.takeLast(100) else list
        val arr = JSONArray()
        for (c in trimmed) {
            arr.put(
                JSONObject().apply {
                    put("pid", c.peerId)
                    put("pn", c.peerName)
                    put("txt", c.text)
                    put("inc", c.incoming)
                    put("m", c.mode)
                    put("t", c.time)
                }
            )
        }
        prefs.edit().putString("chats_json", arr.toString()).apply()
    }

    @Synchronized
    fun clearChats() {
        prefs.edit().remove("chats_json").apply()
    }

    @Synchronized
    fun getLogs(): List<CallLogEntry> {
        val raw = prefs.getString("logs_json", "[]") ?: "[]"
        val list = mutableListOf<CallLogEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    CallLogEntry(
                        peerName = o.optString("pn"),
                        peerAddr = o.optString("pa"),
                        mode = o.optString("m", "Wi-Fi"),
                        type = o.optString("tp", "কল"),
                        durationSec = o.optLong("dur"),
                        time = o.optLong("t")
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }

    @Synchronized
    fun addLog(entry: CallLogEntry) {
        val list = getLogs().toMutableList()
        list.add(0, entry)
        val trimmed = if (list.size > 60) list.take(60) else list
        val arr = JSONArray()
        for (l in trimmed) {
            arr.put(
                JSONObject().apply {
                    put("pn", l.peerName)
                    put("pa", l.peerAddr)
                    put("m", l.mode)
                    put("tp", l.type)
                    put("dur", l.durationSec)
                    put("t", l.time)
                }
            )
        }
        prefs.edit().putString("logs_json", arr.toString()).apply()
    }

    @Synchronized
    fun clearLogs() {
        prefs.edit().remove("logs_json").apply()
    }

    companion object {
        fun formatTime(ts: Long): String {
            return try {
                SimpleDateFormat("dd/MM hh:mm a", Locale.US).format(Date(ts))
            } catch (_: Exception) {
                ""
            }
        }

        fun formatDuration(sec: Long): String {
            val s = sec.coerceAtLeast(0)
            return String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
        }
    }
}
// END_OF_FILE
