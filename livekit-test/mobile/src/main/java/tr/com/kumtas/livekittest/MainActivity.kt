package tr.com.kumtas.livekittest

import android.Manifest
import android.app.Activity
import android.os.Bundle
import android.content.pm.PackageManager
import android.widget.*
import io.livekit.android.LiveKit
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var room: Room? = null
    private var listener: Job? = null
    private lateinit var address: EditText
    private lateinit var status: TextView
    private lateinit var connect: Button
    private val tests = mutableListOf<Button>()

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 48, 32, 32) }
        setContentView(panel)
        panel.addView(TextView(this).apply { text = "Yakut · LiveKit ses testi"; textSize = 24f })
        address = EditText(this).apply { hint = "Bilgisayardaki bağlantı adresi"; setSingleLine() }
        panel.addView(address)
        connect = Button(this).apply {
            text = "Bağlan"
            setOnClickListener {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) join()
                else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            }
        }
        panel.addView(connect)
        status = TextView(this).apply { text = "Aynı Wi-Fi ağındaki test sunucusunun adresini gir."; textSize = 18f }
        panel.addView(status)
        for ((label, action) in listOf("Emel kaydını dene" to "mp3", "Anlık yanıtı dene" to "live")) {
            val button = Button(this).apply {
                text = label; isEnabled = false
                setOnClickListener { scope.launch { room?.localParticipant?.publishData(action.toByteArray(), topic = "test")
                    ?.onFailure { status.text = "İstek gönderilemedi" } } }
            }
            panel.addView(button); tests.add(button)
        }
    }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) join()
        else status.text = "Ses testi için mikrofon izni gerekli."
    }
    private fun join() {
        if (!connect.isEnabled) return
        connect.isEnabled = false
        status.text = "Odaya bağlanılıyor…"
        scope.launch {
            try {
                val pairing = address.text.toString().trim()
                val credentials = withContext(Dispatchers.IO) {
                    val url = URL(if ("://" in pairing) pairing else "http://$pairing")
                    require(url.protocol in listOf("http","https"))
                    val conn = url.openConnection() as HttpURLConnection
                    conn.connectTimeout = 6000; conn.readTimeout = 6000; conn.instanceFollowRedirects = false
                    try { JSONObject(conn.inputStream.bufferedReader().use { it.readText() }) } finally { conn.disconnect() }
                }
                val active = LiveKit.create(applicationContext)
                room = active
                listener = launch { active.events.collect { event ->
                    when (event) {
                        is RoomEvent.DataReceived -> if (event.topic == "status") {
                            status.text = event.data.toString(Charsets.UTF_8)
                            tests.forEach { it.isEnabled = true }
                        }
                        is RoomEvent.Disconnected -> { tests.forEach { it.isEnabled = false }; status.text = "Bağlantı kapandı"; connect.isEnabled = true }
                        else -> Unit
                    }
                } }
                active.connect(credentials.getString("url"), credentials.getString("token"))
                check(active.localParticipant.setMicrophoneEnabled(true)) { "Mikrofon açılamadı" }
                if (tests.none { it.isEnabled }) status.text = "Mikrofon açık. Yakut hazırlanıyor…"
            } catch (e: Exception) {
                room?.disconnect(); listener?.cancel(); room?.release(); room = null
                status.text = "Bağlantı kurulamadı: ${e.localizedMessage}"; connect.isEnabled = true
            }
        }
    }
    override fun onDestroy() {
        scope.cancel(); room?.disconnect(); room?.release(); super.onDestroy()
    }
}
