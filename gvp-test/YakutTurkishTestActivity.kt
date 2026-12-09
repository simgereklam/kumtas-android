package com.m15.gvp

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.media.AudioTrack
import android.media.AudioAttributes
import android.media.AudioFormat
import android.widget.EditText
import android.text.InputType
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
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
    private var pcmTrack: AudioTrack? = null
    private var apiKeyField: EditText? = null
    private val playbackEpoch = AtomicInteger(0)
    @Volatile private var geminiBusy = false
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
        apiKeyField = EditText(this).apply { hint = "Gemini API anahtarı (yalnızca bellekte)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        root.addView(apiKeyField)
        fun addButton(label: String, action: () -> Unit) {
            root.addView(Button(this).apply { text = label; setOnClickListener { action() } })
        }
        addButton("Mikrofonu başlat") { begin() }
        addButton("Yakut konuşsun (Android TTS)") { speak() }
        addButton("Yakut konuşsun (Gemini PCM - MP3 yok)") { speakGemini() }
        addButton("Konuşmayı durdur") { stopAllAudio(); speaking = false; paused = true; report("Elle durduruldu") }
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
            "dur", "sus" -> { stopAllAudio(); speaking = false; paused = true }
            "devam_et" -> speak()
            "yakut" -> report("Yakut uyandırma komutu alındı")
        }
    }
    private fun stopAllAudio() {
        playbackEpoch.incrementAndGet()
        tts?.stop()
        synchronized(this) {
            try { pcmTrack?.pause(); pcmTrack?.flush(); pcmTrack?.release() } catch (_: Exception) {}
            pcmTrack = null
        }
    }

    private fun speakGemini() {
        val key = apiKeyField?.text?.toString()?.trim().orEmpty()
        if (key.isEmpty()) { report("Gemini anahtarını gir; GitHub'a kaydedilmez."); return }
        if (geminiBusy) { report("Önceki Gemini isteği devam ediyor."); return }
        stopAllAudio()
        paused = false
        speaking = false
        val epoch = playbackEpoch.get()
        geminiBusy = true
        report("Gemini Türkçe PCM ses isteniyor...")
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent")
                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-goog-api-key", key)
                val payload = JSONObject().put("contents", org.json.JSONArray().put(
                    JSONObject().put("parts", org.json.JSONArray().put(
                        JSONObject().put("text", "Aşağıdaki metni doğal Türkçe, sıcak bir kadın sesiyle oku: " + script)
                    ))
                )).put("generationConfig", JSONObject()
                    .put("responseModalities", org.json.JSONArray().put("AUDIO"))
                    .put("speechConfig", JSONObject().put("voiceConfig",
                        JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Kore")))))
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val response = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    .bufferedReader().use { it.readText() }
                if (code !in 200..299) throw IllegalStateException("HTTP $code: " + response.take(240))
                val audio = JSONObject(response).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                    .getJSONObject("inlineData")
                val mime = audio.optString("mimeType", "")
                var bytes = Base64.decode(audio.getString("data"), Base64.DEFAULT)
                // Some endpoints include a WAV header; AudioTrack needs raw PCM.
                if (bytes.size > 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") {
                    var at = 12
                    while (at + 8 <= bytes.size) {
                        val len = (bytes[at+4].toInt() and 255) or ((bytes[at+5].toInt() and 255) shl 8) or
                            ((bytes[at+6].toInt() and 255) shl 16) or ((bytes[at+7].toInt() and 255) shl 24)
                        if (String(bytes, at, 4, Charsets.US_ASCII) == "data") {
                            bytes = bytes.copyOfRange(at+8, minOf(bytes.size, at+8+len)); break
                        }
                        if (len < 0 || at + 8 + len > bytes.size) break
                        at += 8 + len + (len and 1)
                    }
                }
                if (playbackEpoch.get() != epoch) return@Thread
                val sampleRate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(maxOf(8192, AudioTrack.getMinBufferSize(sampleRate,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                synchronized(this) {
                    if (playbackEpoch.get() != epoch) { track.release(); return@Thread }
                    pcmTrack = track
                    speaking = true
                    track.play()
                }
                report("Gemini PCM çalıyor: $mime")
                var offset = 0
                while (offset < bytes.size && playbackEpoch.get() == epoch) {
                    val n = track.write(bytes, offset, minOf(4096, bytes.size-offset), AudioTrack.WRITE_BLOCKING)
                    if (n <= 0) break
                    offset += n
                }
                if (playbackEpoch.get() == epoch) {
                    val frames = track.playbackHeadPosition
                    val written = offset / 2
                    val waitMs = ((written - frames).coerceAtLeast(0) * 1000L / sampleRate).coerceAtMost(30000)
                    Thread.sleep(waitMs)
                }
                synchronized(this) {
                    if (pcmTrack === track) {
                        try { track.stop(); track.release() } catch (_: Exception) {}
                        pcmTrack = null
                        speaking = false
                    }
                }
            } catch (e: Exception) {
                report("Gemini ses hatası: " + (e.message ?: e.javaClass.simpleName))
            } finally {
                conn?.disconnect()
                geminiBusy = false
            }
        }.start()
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
        capture?.stop(); kws?.close(); stopAllAudio(); tts?.shutdown(); executor.shutdownNow()
        super.onDestroy()
    }
}
