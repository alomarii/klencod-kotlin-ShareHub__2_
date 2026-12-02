package com.sharehub

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.io.File

data class Rec(val name: String, val incoming: Boolean, val size: Long, val time: Long, val uri: String)
data class Group(val id: String, val name: String, val locked: Boolean, val device: String = "")
data class Transfer(val name: String, val total: Long, val done: Long, val incoming: Boolean, val finished: Boolean = false,
                    val uri: Uri? = null, val speed: Long = 0, val t: Long = System.currentTimeMillis(), val b: Long = 0)

object Hub {
    private const val SERVICE = "com.sharehub.service"
    private lateinit var app: Context
    private lateinit var client: ConnectionsClient
    private var strategy = Strategy.P2P_CLUSTER
    private val deviceName get() = Device.profile.name

    val groups = mutableStateListOf<Group>()
    val members = mutableStateMapOf<String, String>()
    val transfers = mutableStateMapOf<Long, Transfer>()
    var groupName by mutableStateOf("")
    var hosting by mutableStateOf(false)
    var scanning by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    val selected = mutableStateListOf<String>()
    private fun targets() = selected.filter { it in members }.ifEmpty { members.keys.toList() }
    private var pin = ""

    private val names = mutableMapOf<Long, String>()
    private val files = mutableMapOf<Long, Payload.File>()

    fun init(ctx: Context) {
        app = ctx.applicationContext
        client = Nearby.getConnectionsClient(app)
        Device.init(app); loadHistory()
    }

    val history = mutableStateListOf<Rec>()
    var keepInternet by mutableStateOf(false)
    private fun prefs() = app.getSharedPreferences("hub", Context.MODE_PRIVATE)
    private fun loadHistory() {
        runCatching {
            history.clear()
            prefs().getString("h", "")!!.lines().forEach { l ->
                l.split("\t").takeIf { it.size == 5 }?.let { history.add(Rec(it[0], it[1] == "1", it[2].toLong(), it[3].toLong(), it[4])) }
            }
        }
    }
    private fun addHistory(r: Rec) {
        history.add(0, r)
        while (history.size > 100) history.removeAt(history.lastIndex)
        prefs().edit().putString("h", history.joinToString("\n") {
            "${it.name.replace(Regex("[\t\n]"), " ")}\t${if (it.incoming) 1 else 0}\t${it.size}\t${it.time}\t${it.uri}"
        }).apply()
    }
    fun clearHistory() { history.clear(); prefs().edit().remove("h").apply() }

    private var auto: Pair<String, String>? = null
    fun qrPayload() = "sharehub|$groupName|$pin"
    private fun startSvc() = androidx.core.content.ContextCompat.startForegroundService(app, android.content.Intent(app, TransferService::class.java))

    // ---------- Quick tap mode (1-to-1, highest throughput) ----------
    var quick by mutableStateOf(false)
    val pending = mutableListOf<Uri>()

    fun startQuickSend() {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val token = (1..6).map { chars.random() }.joinToString("")
        quick = true; strategy = Strategy.P2P_POINT_TO_POINT
        Tap.token = token; groupName = "Q:$token"; hosting = true; pin = ""; startSvc()
        client.startAdvertising(
            "Q:$token|$deviceName|0|${Device.profile.tier}", SERVICE, connCb,
            AdvertisingOptions.Builder().setStrategy(strategy).setLowPower(false).setDisruptiveUpgrade(true).build()
        )
    }

    fun startQuickReceive() { quick = true; strategy = Strategy.P2P_POINT_TO_POINT; startScan() }

    /** Called when the NFC tap delivers the sender's token. */
    fun connectToken(token: String) {
        val name = "Q:$token"
        groups.firstOrNull { it.name == name }?.let { auto = null; join(it, ""); return }
        auto = name to ""
    }

    // ---------- Create / Join ----------
    fun createGroup(name: String, password: String) {
        groupName = name; hosting = true; pin = password; startSvc()
        client.startAdvertising(
            "$name|$deviceName|${if (password.isEmpty()) 0 else 1}|${Device.profile.tier}", SERVICE, connCb,
            AdvertisingOptions.Builder().setStrategy(strategy).setLowPower(false).setDisruptiveUpgrade(quick || !keepInternet).build()
        )
    }

    fun startScan(autoName: String? = null, autoPin: String = "") {
        scanning = true; groups.clear(); error = null
        auto = autoName?.let { it to autoPin }; startSvc()
        client.startDiscovery(SERVICE, object : EndpointDiscoveryCallback() {
            override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
                val p = info.endpointName.split("|")
                if (groups.none { it.id == id }) {
                    val g = Group(id, p[0], p.getOrNull(2) == "1", p.getOrElse(1) { "" })
                    groups.add(g)
                    auto?.let { if (it.first == g.name) { auto = null; join(g, it.second) } }
                }
            }
            override fun onEndpointLost(id: String) { groups.removeAll { it.id == id } }
        }, DiscoveryOptions.Builder().setStrategy(strategy).setLowPower(false).build())
    }

    fun join(g: Group, password: String) {
        groupName = g.name; error = null
        client.requestConnection("x|$deviceName|$password|${Device.profile.tier}", g.id, connCb)
    }

    fun leave() {
        client.stopAllEndpoints(); client.stopAdvertising(); client.stopDiscovery()
        app.stopService(android.content.Intent(app, TransferService::class.java)); auto = null
        members.clear(); groups.clear(); transfers.clear(); selected.clear()
        hosting = false; scanning = false; groupName = ""; pin = ""; error = null
        quick = false; strategy = Strategy.P2P_CLUSTER; Tap.token = null; pending.clear()
    }

    private val connCb = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            val p = info.endpointName.split("|")
            if (hosting && pin.isNotEmpty() && p.getOrNull(2) != pin) { client.rejectConnection(id); return }
            members[id] = p.getOrElse(1) { "?" } + " " + "⚡".repeat(p.getOrNull(3)?.toIntOrNull() ?: 1)
            client.acceptConnection(id, payloadCb)
        }
        override fun onConnectionResult(id: String, r: ConnectionResolution) {
            if (!r.status.isSuccess) { members.remove(id); if (!hosting) error = "تعذّر الاتصال، تأكد من كلمة السر" }
            else {
                client.stopDiscovery()
                if (quick) { client.stopAdvertising(); Tap.token = null }
                if (pending.isNotEmpty()) { val l = pending.toList(); pending.clear(); l.forEach { sendUri(it) } }
            }
        }
        override fun onDisconnected(id: String) { members.remove(id); selected.remove(id) }
    }

    // ---------- Sending ----------
    fun sendUri(uri: Uri) {
        val ids = targets().ifEmpty { return }
        val name = app.contentResolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
        } ?: "file"
        val pfd = app.contentResolver.openFileDescriptor(uri, "r") ?: return
        push(Payload.fromFile(pfd), name, ids)
    }

    // Split APKs are zipped into one .apks file so the app arrives complete
    fun sendApp(label: String, paths: List<String>) {
        val ids = targets().ifEmpty { return }
        val safe = label.replace(Regex("[^\\p{L}\\p{N} _-]"), "_")
        if (paths.size == 1) { push(Payload.fromFile(File(paths[0])), "$safe.apk", ids); return }
        Thread {
            val out = File(app.cacheDir, "$safe.apks")
            java.util.zip.ZipOutputStream(out.outputStream().buffered()).use { z ->
                paths.forEach { p ->
                    z.putNextEntry(java.util.zip.ZipEntry(File(p).name))
                    File(p).inputStream().use { it.copyTo(z, 1 shl 20) }
                    z.closeEntry()
                }
            }
            push(Payload.fromFile(out), "$safe.apks", ids)
        }.start()
    }

    private fun push(p: Payload, name: String, ids: List<String>) {
        client.sendPayload(ids, Payload.fromBytes("${p.id}:$name".toByteArray()))
        client.sendPayload(ids, p)
        transfers[p.id] = Transfer(name, 1, 0, incoming = false)
    }

    fun cancel(id: Long) { client.cancelPayload(id); transfers.remove(id) }

    // ---------- Receiving ----------
    private val payloadCb = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, p: Payload) {
            when (p.type) {
                Payload.Type.BYTES -> String(p.asBytes()!!).split(":", limit = 2).let {
                    names[it[0].toLong()] = it[1]
                }
                Payload.Type.FILE -> {
                    files[p.id] = p.asFile()!!
                    transfers[p.id] = Transfer(names[p.id] ?: "file", 1, 0, incoming = true)
                }
            }
        }

        override fun onPayloadTransferUpdate(id: String, u: PayloadTransferUpdate) {
            val old = transfers[u.payloadId] ?: return
            val name = names[u.payloadId] ?: old.name
            when (u.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS ->
                {
                    val now = System.currentTimeMillis(); val dt = now - old.t
                    val tick = dt >= 500
                    val sp = if (tick) (u.bytesTransferred - old.b) * 1000 / dt else old.speed
                    transfers[u.payloadId] = old.copy(
                        name = name, total = u.totalBytes.coerceAtLeast(1), done = u.bytesTransferred, speed = sp,
                        t = if (tick) now else old.t, b = if (tick) u.bytesTransferred else old.b)
                }
                PayloadTransferUpdate.Status.SUCCESS -> {
                    val saved = files.remove(u.payloadId)?.let { save(it, name) }
                    transfers[u.payloadId] = old.copy(name = name, done = old.total, finished = true, speed = 0, uri = saved)
                    if (!old.finished) addHistory(Rec(name, old.incoming, old.total, System.currentTimeMillis(), saved?.toString() ?: ""))
                }
                PayloadTransferUpdate.Status.FAILURE -> transfers.remove(u.payloadId)
            }
        }
    }

    private fun save(f: Payload.File, name: String): Uri? {
        val src = f.asUri() ?: return null
        val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/ShareHub")
        }
        val dst = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
        app.contentResolver.openInputStream(src)?.use { i ->
            app.contentResolver.openOutputStream(dst)?.use { o -> i.copyTo(o, 1 shl 20) }
        }
        runCatching { app.contentResolver.delete(src, null, null) }
        return dst
    }
}
