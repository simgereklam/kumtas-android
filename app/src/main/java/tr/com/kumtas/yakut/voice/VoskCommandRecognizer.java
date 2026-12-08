package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ready-made offline Turkish streaming command recognizer powered by Vosk Android
 * (com.alphacephei:vosk-android + official vosk-model-small-tr-0.3 Kaldi TDNN-F model).
 *
 * Runs completely off the 10ms audio loop on a dedicated background thread:
 * - Unpacks bundled assets/vosk-model-tr/ once to app filesDir.
 * - Uses dynamic command grammar when supported by the model graph (Gr.fst), with automatic
 *   fallback to full Turkish vocabulary decoding.
 * - Detects "dur" / "sus" / "bekle" / "konuşma" in real time (~120-200ms) over WebRTC AEC3
 *   during playback, and "devam et" / "konuş" while paused — with zero internet latency,
 *   zero rate limits, and zero Whisper hallucinations.
 */
public final class VoskCommandRecognizer implements AutoCloseable {
    private static final String TAG = "YakutVoskTR";
    private static final String ASSET_MODEL_DIR = "vosk-model-tr";
    private static final int CHUNK_SAMPLES = 320; // 20ms @ 16 kHz for snappy single-syllable "dur"/"sus"

    // Focused candidate words (filtered against model words.txt so OOV words never break Kaldi grammar)
    private static final String[] PLAYBACK_GRAMMAR_CANDIDATES = {
            "dur", "durun", "durdur", "durdu", "sus", "susun", "sussun",
            "bekle", "konuşma", "yeter", "yakut"
    };

    private static final String[] PAUSED_GRAMMAR_CANDIDATES = {
            "devam", "devam et", "devam edin", "konuş", "konuşabilirsin",
            "anlat", "yakut"
    };

    public interface CommandCallback {
        void onCommandDetected(String command, String rawVoskText);
    }

    private static final class AudioPacket {
        final short[] pcm;
        final boolean playing;
        final boolean paused;
        final boolean resetOnly;
        final String ownSpokenText;

        AudioPacket(short[] pcm, boolean playing, boolean paused, String ownSpokenText, boolean resetOnly) {
            this.pcm = pcm;
            this.playing = playing;
            this.paused = paused;
            this.resetOnly = resetOnly;
            this.ownSpokenText = ownSpokenText == null ? "" : ownSpokenText;
        }

        static AudioPacket softResetMarker(boolean playing) {
            return new AudioPacket(null, playing, !playing, "", true);
        }
    }

    private final Context appContext;
    private final CommandCallback callback;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "Yakut-VoskTR"));
    private final ArrayBlockingQueue<AudioPacket> queue = new ArrayBlockingQueue<>(48);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean pendingHardReset = new AtomicBoolean(false);

    private final short[] accum = new short[CHUNK_SAMPLES];
    private int accumLen = 0;

    private volatile Model model;
    private volatile Recognizer playbackRecognizer;
    private volatile Recognizer pausedRecognizer;
    private volatile boolean ready = false;
    private volatile boolean grammarActive = false;
    private volatile String status = "yükleniyor";
    private volatile String lastHeard = "";

    public VoskCommandRecognizer(Context context, CommandCallback callback) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        executor.execute(this::initAndRunLoop);
    }

    public boolean isReady() {
        return ready && !closed.get();
    }

    public String getStatus() {
        return status;
    }

    public String getLastHeard() {
        return lastHeard;
    }

    /**
     * Hard reset on play/pause state transitions: clears queued stale audio and resets decoders.
     */
    public void requestReset() {
        accumLen = 0;
        queue.clear();
        pendingHardReset.set(true);
    }

    /**
     * In-band soft reset after a silence flush: flushes any remaining samples and queues a reset
     * marker AFTER all pending packets so trailing "dur"/"sus" packets are NEVER dropped!
     */
    public void requestSoftReset(boolean playing) {
        if (!ready || closed.get()) return;
        if (accumLen > 0) {
            short[] tail = new short[CHUNK_SAMPLES];
            System.arraycopy(accum, 0, tail, 0, accumLen);
            accumLen = 0;
            queue.offer(new AudioPacket(tail, playing, !playing, "", false));
        }
        queue.offer(AudioPacket.softResetMarker(playing));
    }

    /**
     * Non-blocking feed from the 10ms audio loop.
     *
     * @param activeSig float samples in [-1, 1] @ 16 kHz (post-AEC3 during playback, raw during pause)
     * @param len       number of samples
     * @param gain      gentle linear boost
     */
    public void feedSamples(
            float[] activeSig,
            int len,
            float gain,
            boolean playing,
            boolean paused,
            String ownSpokenText
    ) {
        if (!ready || closed.get() || activeSig == null || len <= 0) return;
        for (int i = 0; i < len; i++) {
            float v = activeSig[i] * gain;
            if (v > 1.0f) v = 1.0f;
            else if (v < -1.0f) v = -1.0f;
            accum[accumLen++] = (short) Math.round(v * 32767f);
            if (accumLen >= CHUNK_SAMPLES) {
                AudioPacket pkt = new AudioPacket(
                        Arrays.copyOf(accum, CHUNK_SAMPLES),
                        playing,
                        paused,
                        ownSpokenText,
                        false
                );
                accumLen = 0;
                if (!queue.offer(pkt)) {
                    queue.poll();
                    queue.offer(pkt);
                }
            }
        }
    }

    private static final java.util.Set<String> PLAYBACK_STOP_WORDS = java.util.Collections.unmodifiableSet(
            new java.util.HashSet<>(Arrays.asList(
                    "dur", "durun", "durdur", "durdu", "dursana",
                    "sus", "susun", "sussun", "sussana", "bekle", "konusma", "yeter"
            ))
    );

    /**
     * Checks whether a Vosk playback hypothesis contains an unambiguous Turkish stop command
     * that is not part of Emel's currently spoken sentence.
     */
    static String matchPlaybackStopWord(String cleanedVoskText, String ownSpokenText) {
        if (cleanedVoskText == null || cleanedVoskText.trim().isEmpty()) return "";
        CommandParser.ParsedCommand cmd = CommandParser.parse(cleanedVoskText, false, true, false, ownSpokenText);
        if (cmd.action == CommandParser.Action.PAUSE_STOP) {
            return cmd.matchedPhrase.isEmpty() ? "dur" : cmd.matchedPhrase;
        }
        String norm = CommandParser.normalize(cleanedVoskText);
        if (norm.isEmpty()) return "";
        String ownNorm = CommandParser.normalize(ownSpokenText);
        java.util.Set<String> ownWords = ownNorm.isEmpty()
                ? java.util.Collections.emptySet()
                : new java.util.HashSet<>(Arrays.asList(ownNorm.split(" ")));
        String[] tokens = norm.split(" ");
        for (int i = tokens.length - 1; i >= 0; i--) {
            String tok = tokens[i];
            if (PLAYBACK_STOP_WORDS.contains(tok) && !ownWords.contains(tok)) {
                return tok;
            }
        }
        return "";
    }

    static boolean matchPlaybackWakeWord(String cleanedVoskText, String ownSpokenText) {
        if (cleanedVoskText == null || cleanedVoskText.trim().isEmpty()) return false;
        String ownNorm = CommandParser.normalize(ownSpokenText);
        if (ownNorm.contains("yakut")) return false;
        String norm = CommandParser.normalize(cleanedVoskText);
        for (String tok : norm.split(" ")) {
            if ("yakut".equals(tok)) return true;
        }
        return false;
    }

    private static java.util.Set<String> loadModelVocab(File modelDir) {
        File wordsFile = new File(modelDir, "graph/words.txt");
        if (!wordsFile.isFile()) {
            wordsFile = new File(modelDir, "words.txt");
        }
        if (!wordsFile.isFile()) return null;
        java.util.Set<String> vocab = new java.util.HashSet<>();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new java.io.FileInputStream(wordsFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                int sp = line.indexOf(' ');
                String w = (sp > 0 ? line.substring(0, sp) : line).trim();
                if (!w.isEmpty()) vocab.add(w);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not inspect words.txt: " + e.getMessage());
            return null;
        }
        return vocab;
    }

    private static String buildGrammarJson(String[] candidates, java.util.Set<String> vocab) {
        StringBuilder sb = new StringBuilder("[");
        int count = 0;
        for (String phrase : candidates) {
            boolean ok = true;
            if (vocab != null && !vocab.isEmpty()) {
                for (String w : phrase.split("\\s+")) {
                    if (!vocab.contains(w)) {
                        ok = false;
                        break;
                    }
                }
            }
            if (ok) {
                if (count > 0) sb.append(", ");
                sb.append('"').append(phrase).append('"');
                count++;
            } else {
                Log.w(TAG, "Skipped OOV Vosk grammar phrase: " + phrase);
            }
        }
        if (count > 0) sb.append(", ");
        sb.append("\"[unk]\"]");
        return sb.toString();
    }

    private void initAndRunLoop() {
        try {
            status = "açılıyor";
            File modelDir = unpackModelIfNeeded();
            if (closed.get()) return;

            status = "başlatılıyor";
            try {
                LibVosk.setLogLevel(LogLevel.WARNINGS);
            } catch (Throwable ignored) {}

            Model loadedModel = new Model(modelDir.getAbsolutePath());
            this.model = loadedModel;

            boolean hasDynamicGraph = new File(modelDir, "graph/Gr.fst").exists()
                    || new File(modelDir, "Gr.fst").exists();
            Recognizer pbRec;
            Recognizer paRec;
            if (hasDynamicGraph) {
                try {
                    java.util.Set<String> vocab = loadModelVocab(modelDir);
                    String[] pbCandidates = PLAYBACK_GRAMMAR_CANDIDATES;
                    if (vocab != null && !vocab.isEmpty() && !vocab.contains("sus") && vocab.contains("süs")) {
                        pbCandidates = Arrays.copyOf(PLAYBACK_GRAMMAR_CANDIDATES, PLAYBACK_GRAMMAR_CANDIDATES.length + 1);
                        pbCandidates[pbCandidates.length - 1] = "süs";
                        Log.i(TAG, "'sus' is OOV in words.txt -> added phonetic stand-in 'süs' to playback grammar");
                    }
                    String pbGrammar = buildGrammarJson(pbCandidates, vocab);
                    String paGrammar = buildGrammarJson(PAUSED_GRAMMAR_CANDIDATES, vocab);
                    Log.i(TAG, "Vosk playback grammar: " + pbGrammar);
                    Log.i(TAG, "Vosk paused grammar: " + paGrammar);
                    pbRec = new Recognizer(loadedModel, 16000.0f, pbGrammar);
                    paRec = new Recognizer(loadedModel, 16000.0f, paGrammar);
                    grammarActive = true;
                } catch (Throwable t) {
                    Log.w(TAG, "Grammar recognizer unavailable, falling back to full Turkish vocab", t);
                    pbRec = new Recognizer(loadedModel, 16000.0f);
                    paRec = new Recognizer(loadedModel, 16000.0f);
                    grammarActive = false;
                }
            } else {
                pbRec = new Recognizer(loadedModel, 16000.0f);
                paRec = new Recognizer(loadedModel, 16000.0f);
                grammarActive = false;
            }
            this.playbackRecognizer = pbRec;
            this.pausedRecognizer = paRec;
            this.ready = true;
            this.status = grammarActive ? "TR-Gramer" : "TR-Hazır";
            Log.i(TAG, "Vosk Turkish dual recognizers ready (" + status + ") at " + modelDir.getAbsolutePath());
        } catch (Throwable t) {
            this.ready = false;
            this.status = "HATA";
            Log.e(TAG, "Vosk Turkish init failed: " + t.getMessage(), t);
            return;
        }

        while (!closed.get()) {
            try {
                AudioPacket pkt = queue.take();
                if (closed.get()) break;
                Recognizer pbRec = this.playbackRecognizer;
                Recognizer paRec = this.pausedRecognizer;
                if (pbRec == null || paRec == null) break;

                if (pendingHardReset.compareAndSet(true, false)) {
                    pbRec.reset();
                    paRec.reset();
                }

                if (pkt.resetOnly) {
                    if (pkt.playing) pbRec.reset();
                    else paRec.reset();
                    continue;
                }

                Recognizer rec = pkt.playing ? pbRec : paRec;
                boolean isFinal = rec.acceptWaveForm(pkt.pcm, pkt.pcm.length);
                String jsonStr = isFinal ? rec.getResult() : rec.getPartialResult();
                String heard = extractText(jsonStr, isFinal);
                if (heard.isEmpty() || "[unk]".equals(heard)) {
                    continue;
                }

                // Strip [unk] tokens produced by grammar mode
                String cleaned = heard.replace("[unk]", " ").replaceAll("\\s+", " ").trim();
                if (cleaned.isEmpty()) {
                    continue;
                }
                lastHeard = cleaned;

                if (pkt.playing) {
                    String matchedStop = matchPlaybackStopWord(cleaned, pkt.ownSpokenText);
                    if (!matchedStop.isEmpty()) {
                        Log.i(TAG, "Vosk PLAYBACK STOP matched [" + matchedStop + "] from '" + cleaned + "' (final=" + isFinal + ")");
                        pbRec.reset();
                        queue.clear();
                        callback.onCommandDetected("dur", cleaned);
                    } else if (isFinal && matchPlaybackWakeWord(cleaned, pkt.ownSpokenText)) {
                        Log.i(TAG, "Vosk PLAYBACK WAKE matched [yakut] from '" + cleaned + "'");
                        pbRec.reset();
                        queue.clear();
                        callback.onCommandDetected("yakut", cleaned);
                    }
                } else if (pkt.paused) {
                    CommandParser.ParsedCommand cmd = CommandParser.parse(
                            cleaned,
                            !isFinal,
                            false,
                            true,
                            ""
                    );
                    if (cmd.action == CommandParser.Action.RESUME || cmd.action == CommandParser.Action.SPEAK) {
                        if (isFinal || cleaned.contains("devam") || cleaned.contains("konuş") || cleaned.contains("konus")) {
                            Log.i(TAG, "Vosk PAUSED RESUME matched [" + cmd.matchedPhrase + "] from '" + cleaned + "' (final=" + isFinal + ")");
                            paRec.reset();
                            queue.clear();
                            callback.onCommandDetected("devam et", cleaned);
                        }
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                Log.w(TAG, "Vosk decode loop error: " + t.getMessage());
            }
        }
    }

    private File unpackModelIfNeeded() throws IOException {
        AssetManager assets = appContext.getAssets();
        String expectedVersion = readAssetText(assets, ASSET_MODEL_DIR + "/model.version").trim();
        if (expectedVersion.isEmpty()) {
            throw new IOException("Vosk model asset manifest missing (" + ASSET_MODEL_DIR + "/model.version)");
        }
        File targetDir = new File(appContext.getFilesDir(), ASSET_MODEL_DIR);
        File versionFile = new File(targetDir, "model.version");
        if (versionFile.isFile()) {
            String installed = readFileText(versionFile).trim();
            if (expectedVersion.equals(installed)) {
                return targetDir;
            }
        }

        if (targetDir.exists()) {
            deleteRecursively(targetDir);
        }
        if (!targetDir.mkdirs() && !targetDir.isDirectory()) {
            throw new IOException("Cannot create Vosk model directory: " + targetDir);
        }

        String filesList = readAssetText(assets, ASSET_MODEL_DIR + "/files.txt");
        String[] lines = filesList.split("\\r?\\n");
        byte[] buf = new byte[16384];
        int copied = 0;
        for (String line : lines) {
            String rel = line.trim();
            if (rel.isEmpty()) continue;
            File outFile = new File(targetDir, rel);
            File parent = outFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("Cannot create directory: " + parent);
            }
            try (InputStream in = assets.open(ASSET_MODEL_DIR + "/" + rel);
                 FileOutputStream out = new FileOutputStream(outFile)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            copied++;
        }
        if (copied == 0) {
            throw new IOException("No Vosk model files listed in " + ASSET_MODEL_DIR + "/files.txt");
        }
        try (FileOutputStream out = new FileOutputStream(versionFile)) {
            out.write((expectedVersion + "\n").getBytes(StandardCharsets.UTF_8));
        }
        Log.i(TAG, "Unpacked " + copied + " Vosk Turkish model files (" + expectedVersion + ")");
        return targetDir;
    }

    private static String extractText(String jsonStr, boolean isFinal) {
        if (jsonStr == null || jsonStr.isEmpty()) return "";
        try {
            JSONObject obj = new JSONObject(jsonStr);
            return obj.optString(isFinal ? "text" : "partial", "").trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String readAssetText(AssetManager assets, String path) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = assets.open(path);
             BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static String readFileText(File file) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursively(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ready = false;
        queue.clear();
        executor.shutdownNow();
        Recognizer pb = this.playbackRecognizer;
        this.playbackRecognizer = null;
        if (pb != null) {
            try { pb.close(); } catch (Throwable ignored) {}
        }
        Recognizer pa = this.pausedRecognizer;
        this.pausedRecognizer = null;
        if (pa != null) {
            try { pa.close(); } catch (Throwable ignored) {}
        }
        Model m = this.model;
        this.model = null;
        if (m != null) {
            try { m.close(); } catch (Throwable ignored) {}
        }
    }
}
