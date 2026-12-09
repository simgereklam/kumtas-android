package com.m15.gvp

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.m15.gvp.audio.DefaultAudioCapture
import tr.com.kumtas.yakut.voice.CustomKwsRecognizer
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.sqrt

class YakutTurkishTestActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var capture: DefaultAudioCapture? = null
    private var kws: CustomKwsRecognizer? = null
    private var tts: TextToSpeech? = null
    private lateinit var status: TextView
    private lateinit var log: TextView
    private var count = 0
    private var lastCheck = 0L
    private var speaking = false
    private var paused = false
    private var lastCommandAt = 0L
    private var lastMeterAt = 0L
    private var maxRms = 0f
    private val script = "Merhaba, ben Yakut. Kumtaş İnşaat hakkında bilgi verebilirim. Beni dur veya sus diyerek durdurabilir, devam et diyerek konuşmamı sürdürebilirsiniz."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,24,24,24) }
        status = TextView(this).apply { textSize = 19f; text = "Türkçe GVP + Yakut komut testi" }
        log = TextView(this).apply { textSize = 15f; text = "Komutlar: dur, sus, devam et, Yakut" }
        root.addView(status)
        fun addButton(label: String, action: () -> Unit) {
            root.addView(Button(this).apply { text = label; setOnClickListener { action() } })
        }
        addButton("Mikrofonu başlat") { begin() }
        addButton("Yakut konuşsun (Türkçe TTS)") { speak() }
        addButton("Konuşmayı durdur") { tts?.stop(); speaking = false; paused = true; report("Elle durduruldu") }
        addButton("Testi sıfırla") { count = 0; kws?.resetState(); report("Sıfırlandı") }
        val scroll = ScrollView(this).apply { addView(log) }
        root.addView(scroll)
        setContentView(root)
        tts = TextToSpeech(this) { code ->
            if (code == TextToSpeech.SUCCESS) {
                tts?.language = Locale.forLanguageTag("tr-TR")
                report("Türkçe TTS hazır")
            } else report("TTS açılamadı: $code")
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 101)
        else begin()
    }

    private fun begin() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 101); return
        }
        if (capture != null) return
        executor.execute {
            val recognizer = CustomKwsRecognizer(assets, "models/kws_tr_commands.tflite")
            kws = recognizer
            if (!recognizer.isReady) { report("KWS model hatası: " + recognizer.loadError); return@execute }
            val audio = DefaultAudioCapture(this)
            capture = audio
            audio.start { pcm ->
                val samples = FloatArray(pcm.size) { pcm[it] / 32768f }
                recognizer.feedSamples(samples, samples.size)
                val now = android.os.SystemClock.elapsedRealtime()
                var power = 0.0
                for (sample in samples) power += sample * sample
                val rms = sqrt(power / samples.size).toFloat()
                if (rms > maxRms) maxRms = rms
                if (now - lastMeterAt >= 700L) {
                    lastMeterAt = now
                    val level = maxRms
                    maxRms = 0f
                    ui.post { status.text = "Algılanan: $count | Mikrofon RMS: %.4f | %s".format(level, if (speaking) "Konuşuyor" else "Bekliyor") }
                }
                if (now - lastCheck < 120L) return@start
                lastCheck = now
                val command = recognizer.detectCurrentWindow(speaking, paused, true, rms, 0.001f)
                if (command.isNotBlank() && now - lastCommandAt > 650L) {
                    lastCommandAt = now
                    ui.post { onCommand(command) }
                }
            }
            report("Mikrofon açık; model hazır. 10 kez dur/devam et deneyin.")
        }
    }

    private fun speak() {
        paused = false
        speaking = true
        tts?.speak(script, TextToSpeech.QUEUE_FLUSH, null, "yakut-test")
        report("Yakut konuşuyor")
    }

    private fun onCommand(command: String) {
        count++
        report("#$count algılandı: $command")
        when (command) {
            "dur", "sus" -> { tts?.stop(); speaking = false; paused = true }
            "devam_et" -> speak()
            "yakut" -> report("Yakut uyandırma komutu alındı")
        }
    }
    private fun report(msg: String) {
        ui.post {
            status.text = "Algılanan komut: $count | " + if (speaking) "Konuşuyor" else "Bekliyor"
            log.text = "• $msg\n" + log.text.toString().take(3500)
        }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) begin()
    }
    override fun onDestroy() {
        capture?.stop(); kws?.close(); tts?.shutdown(); executor.shutdownNow()
        super.onDestroy()
    }
}
