package tr.com.kumtas.yakut.voice;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Context-aware Turkish voice command parser and self-echo filter.
 * Recognizes "sus", "dur", "devam et", and "konuş" reliably both during
 * normal conversation and mid-playback barge-in.
 */
public final class CommandParser {
    private static final Locale TR = new Locale("tr", "TR");

    public enum Action {
        NONE,
        PAUSE_STOP,
        RESUME,
        SPEAK
    }

    public static final class ParsedCommand {
        public final Action action;
        public final String matchedPhrase;
        public final String remainder;

        public ParsedCommand(Action action, String matchedPhrase, String remainder) {
            this.action = action;
            this.matchedPhrase = matchedPhrase == null ? "" : matchedPhrase;
            this.remainder = remainder == null ? "" : remainder;
        }

        public static ParsedCommand none() {
            return new ParsedCommand(Action.NONE, "", "");
        }
    }

    private static final Set<String> FILLERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "yakut", "asistan", "tamam", "peki", "lutfen", "hadi", "haydi", "hey", "ya",
            "bi", "bir", "biraz", "simdi", "sen", "artik", "tekrar", "hemen", "alo", "efendim"
    )));

    private static final Pattern EXPLICIT_STOP_EXACT = Pattern.compile(
            "^(?:sus+|susun|sussana|susar misin|susabilir misin|sessiz ol|konusma|konusmayi kes|konusmayi durdur|yeter|bu kadar yeter|dur+|durun|dursana|durur musun|durabilir misin|durdur|bekle|bi saniye|bir saniye|bi dakika|bir dakika)$"
    );

    private static final Pattern EXPLICIT_STOP_TAIL = Pattern.compile(
            "(?:^|\\s)(sus+|susun|sussana|susar misin|susabilir misin|sessiz ol|konusma|konusmayi kes|konusmayi durdur|dur+|durun|dursana|durur musun|durdur|bekle|bi saniye|bir saniye|bi dakika|bir dakika)(?:\\s+(?:lutfen|yakut|artik|ya|bi))?$"
    );

    // Strictly unambiguous stop variants only — never accept 2-letter echo fragments like "su", "du", "bur"!
    private static final Set<String> PLAYBACK_STOP_TWINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "suss", "durr", "durdur", "yeter"
    )));

    private static final Pattern EXPLICIT_RESUME_EXACT = Pattern.compile(
            "^(?:devam|devam et|devam edin|devam edebilirsin|devam edebilir misin|devam edelim|devamet|de vam et|kaldigin yerden devam et|kaldigin yerden devam|kaldigin yerden)$"
    );

    private static final Pattern EXPLICIT_RESUME_TAIL = Pattern.compile(
            "(?:^|\\s)(devam et|devam edin|devam edebilirsin|devam edebilir misin|devam edelim|devamet|de vam et|kaldigin yerden devam et|kaldigin yerden devam)(?:\\s+(?:lutfen|yakut|artik|ya))?$"
    );

    private static final Set<String> PAUSED_RESUME_TWINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "devam", "devam et", "devam e", "devamet", "devam eti",
            "devam etti", "devam ettir", "devam etsene", "devam ed", "devam ediyorum",
            "devam ediyor", "devam edebilir", "devam etmek", "devam edelim"
    )));

    private static final Pattern EXPLICIT_SPEAK_EXACT = Pattern.compile(
            "^(?:konus|konusun|konussana|konusabilirsin|konusabilir misin|anlat|anlat bakalim)$"
    );

    private static final Pattern SPEAK_PREFIX_WITH_QUESTION = Pattern.compile(
            "^(?:(?:yakut|asistan|tamam|peki|hadi|haydi|simdi|sen|lutfen|tekrar)\\s+)*(?:konus|konusun|konussana|konusabilirsin|konusabilir misin)\\s+(.+)$"
    );

    private static final Set<String> PAUSED_SPEAK_TWINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "konus", "konusabilir", "konusmaya basla"
    )));

    private static final Set<String> WHISPER_HALLUCINATIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "izlediginiz icin tesekkur ederim",
            "izlediginiz icin tesekkurler",
            "abone olmayi unutmayin",
            "abone olmak icin",
            "kanalima abone olmak icin",
            "kanalimiza abone olmak icin",
            "kanalimiza abone olun",
            "kanalima abone olun",
            "abone olun",
            "rica ederim her zaman buradayim",
            "rica ederim herzaman buradayim",
            "kanalima abone olmayi unutmayin",
            "altyazi",
            "altyazi m k",
            "amara org",
            "m k",
            "bizi izlediginiz icin tesekkur ederiz"
    )));

    public static final class WakeWordResult {
        public final boolean matched;
        public final String remainder;

        public WakeWordResult(boolean matched, String remainder) {
            this.matched = matched;
            this.remainder = remainder == null ? "" : remainder;
        }
    }

    private static final Pattern WAKE_WORD_PREFIX = Pattern.compile(
            "^(?:(?:hey|alo|merhaba|merhabalar|selam|selamlar|efendim|sayin|lutfen|hadi|haydi|tamam|peki|simdi)\\s+)*"
                    + "(?:yakut|yakut[a-z]?|yakup|yakud|yakit|yagut|yagup|ya\\s+kut|ya\\s+gut|ya\\s+kit|yaku)(?:\\s+(?:bey|hanim|asistan))?"
                    + "(?:\\s+(.*))?$"
    );

    private static final Pattern WAKE_WORD_ANYWHERE = Pattern.compile(
            "(?:^|\\s)(?:yakut|yakup|yakud|yakit|yagut|yagup|ya\\s+kut|ya\\s+gut|ya\\s+kit)(?:$|\\s)"
    );

    private static final String[] KUMTAS_DOMAIN_KEYWORDS = {
            "kumtas", "kentsel", "donusum", "donusme", "6306", "yarisi bizden", "kira", "tasinma",
            "hibe", "kredi", "destek", "kat karsiligi", "imar", "taks", "kaks", "emsal", "karot",
            "riskli", "bina", "daire", "konut", "proje", "referans", "malzeme", "asansor", "beton",
            "demir", "kombi", "pimapen", "adres", "telefon", "whatsapp", "iletisim", "kesif",
            "kurumsal", "hizmet", "bolge", "ilce", "bahcelievler", "bagcilar", "bakirkoy", "avcilar",
            "esenler", "gungoren", "kucukcekmece", "yenibosna", "zeytinburnu", "basvuru", "sure",
            "malik", "haklari", "insaat", "muteahhit", "sozlesme", "tahliye", "ruhsat", "iskan"
    };

    private CommandParser() {}

    /**
     * Detects whether the user addressed "Yakut" (including common Whisper phonetic spellings
     * such as "ya gut", "yakup", "yaküt", "ya kut", "yagut") and strips the wake phrase so the
     * remainder can be answered directly (e.g. "Yakut, kira yardımı ne kadar?" -> "kira yardımı ne kadar?").
     */
    public static WakeWordResult extractWakeWord(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) {
            return new WakeWordResult(false, "");
        }
        String norm = normalize(rawText);
        if (norm.isEmpty()) {
            return new WakeWordResult(false, "");
        }
        Matcher m = WAKE_WORD_PREFIX.matcher(norm);
        if (m.matches()) {
            String stripped = rawText.trim().replaceFirst(
                    "(?iu)^(?:(?:hey|alo|merhaba|merhabalar|selam|selamlar|efendim|sayın|sayin|lütfen|lutfen|hadi|haydi|tamam|peki|şimdi|simdi)[\\s,!?.:;-]+)*"
                            + "(?:yakut|yaküt|yakup|yakud|yakıt|yakit|yagut|yagüt|yagup|ya\\s+kut|ya\\s+gut|ya\\s+güt|ya\\s+kıt|yaku)(?:[\\s,!?.:;-]+(?:bey|hanım|hanim|asistan))?[\\s,!?.:;-]*",
                    ""
            ).trim();
            return new WakeWordResult(true, stripped);
        }
        // Also allow "... Yakut" at the end of a question (e.g. "Kira yardımı ne kadar Yakut?")
        if (WAKE_WORD_ANYWHERE.matcher(norm).find()) {
            String stripped = rawText.replaceAll(
                    "(?iu)(?:^|[\\s,!?.:;-]+)(?:hey\\s+|alo\\s+)?(?:yakut|yaküt|yakup|yakud|yakıt|yakit|yagut|yagüt|yagup|ya\\s+kut|ya\\s+gut|ya\\s+güt|ya\\s+kıt)(?:\\s+(?:bey|hanım|hanim))?(?=$|[\\s,!?.:;-]+)",
                    " "
            ).replaceAll("\\s+", " ").trim();
            return new WakeWordResult(true, stripped);
        }
        return new WakeWordResult(false, "");
    }

    /**
     * Returns true if the text is clearly about Kumtaş İnşaat / kentsel dönüşüm topics.
     */
    public static boolean isKumtasDomainText(String rawText) {
        String norm = normalize(rawText);
        if (norm.isEmpty()) return false;
        for (String kw : KUMTAS_DOMAIN_KEYWORDS) {
            if (norm.contains(kw)) return true;
        }
        return false;
    }

    public static String normalize(String input) {
        if (input == null) return "";
        String lower = input.toLowerCase(TR);
        String decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            if (Character.getType(c) == Character.NON_SPACING_MARK) continue;
            if (c == 'ı') c = 'i';
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
            } else {
                sb.append(' ');
            }
        }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    public static boolean isWhisperHallucination(String rawText) {
        String norm = normalize(rawText);
        if (norm.isEmpty()) return true;
        return WHISPER_HALLUCINATIONS.contains(norm);
    }

    /**
     * Returns true if {@code candidateRaw} looks like residual echo from {@code assistantSpokenRaw}.
     */
    public static boolean isLikelySelfEcho(String candidateRaw, String assistantSpokenRaw) {
        String heard = normalize(candidateRaw);
        String own = normalize(assistantSpokenRaw);
        if (heard.isEmpty() || own.isEmpty()) return false;
        if (heard.length() >= 4 && own.contains(heard)) return true;

        String[] heardWords = heard.split(" ");
        if (heardWords.length < 2) {
            return heard.length() >= 4 && containsWord(own, heard);
        }
        Set<String> ownWords = new HashSet<>(Arrays.asList(own.split(" ")));
        int checked = 0;
        int matched = 0;
        for (String w : heardWords) {
            if (w.length() < 2) continue;
            checked++;
            if (ownWords.contains(w)) matched++;
        }
        return checked > 0 && ((double) matched / checked) >= 0.65;
    }

    /**
     * Parses a partial or final transcript into a control command.
     *
     * @param rawText                    raw transcript text
     * @param isPartial                  true if this is an interim/partial hypothesis
     * @param assistantSpeakingOrThinking true if Yakut is currently speaking or generating an answer
     * @param assistantPaused            true if Yakut is currently in PAUSED_MUTED state
     * @param currentlySpokenText        text currently being played by Yakut (for echo rejection)
     */
    public static ParsedCommand parse(
            String rawText,
            boolean isPartial,
            boolean assistantSpeakingOrThinking,
            boolean assistantPaused,
            String currentlySpokenText
    ) {
        String norm = normalize(rawText);
        if (norm.isEmpty()) return ParsedCommand.none();

        String core = stripEdgeFillers(norm);
        String own = normalize(currentlySpokenText);

        // 1. PRIORITY ONE: PAUSE / STOP ("sus", "dur", "konuşma", ...)
        if (EXPLICIT_STOP_EXACT.matcher(core).matches()) {
            if (!assistantSpeakingOrThinking || !isExactEchoPhrase(norm, own)) {
                return new ParsedCommand(Action.PAUSE_STOP, core, "");
            }
        }
        Matcher stopTail = EXPLICIT_STOP_TAIL.matcher(norm);
        if (stopTail.find()) {
            String matched = stopTail.group(1);
            String prefix = norm.substring(0, stopTail.start()).trim();
            boolean validPrefix = prefix.isEmpty()
                    || isOnlyFillers(prefix)
                    || (assistantSpeakingOrThinking && isLikelySelfEcho(prefix, own));
            if (validPrefix && (!assistantSpeakingOrThinking || !containsWord(own, matched))) {
                return new ParsedCommand(Action.PAUSE_STOP, matched, "");
            }
        }
        if (assistantSpeakingOrThinking) {
            // During playback, "sus" / "dur" / "konusma" can appear at the start, middle, OR end
            // surrounded by Yakut's own residual echo (e.g. "kentsel donusum sus projeleri").
            String[] words = norm.split(" ");
            for (String w : words) {
                if ((w.equals("sus") || w.equals("suss") || w.equals("susun") || w.equals("sussana")
                        || w.equals("konusma") || w.equals("dur") || w.equals("durr") || w.equals("durun") || w.equals("dursana"))
                        && !containsWord(own, w)) {
                    return new ParsedCommand(Action.PAUSE_STOP, w, "");
                }
            }
            String lastWord = words[words.length - 1];
            if (PLAYBACK_STOP_TWINS.contains(lastWord) && !containsWord(own, lastWord)) {
                String prefix = words.length == 1 ? "" : norm.substring(0, norm.lastIndexOf(' ')).trim();
                if (prefix.isEmpty() || isOnlyFillers(prefix) || isLikelySelfEcho(prefix, own)) {
                    return new ParsedCommand(Action.PAUSE_STOP, lastWord, "");
                }
            }
            // Also catch standalone acoustic twin at the start followed by echo (e.g. "su kentsel donusum")
            if (words.length >= 2 && PLAYBACK_STOP_TWINS.contains(words[0]) && !containsWord(own, words[0])) {
                String rest = norm.substring(norm.indexOf(' ') + 1).trim();
                if (isLikelySelfEcho(rest, own)) {
                    return new ParsedCommand(Action.PAUSE_STOP, words[0], "");
                }
            }
        }

        // 2. PRIORITY TWO: RESUME ("devam et", "devam", ...)
        if (EXPLICIT_RESUME_EXACT.matcher(core).matches()) {
            if (!assistantSpeakingOrThinking || !isExactEchoPhrase(norm, own)) {
                return new ParsedCommand(Action.RESUME, core, "");
            }
        }
        Matcher resumeTail = EXPLICIT_RESUME_TAIL.matcher(norm);
        if (resumeTail.find()) {
            String matched = resumeTail.group(1);
            String prefix = norm.substring(0, resumeTail.start()).trim();
            boolean validPrefix = prefix.isEmpty()
                    || isOnlyFillers(prefix)
                    || (assistantSpeakingOrThinking && isLikelySelfEcho(prefix, own));
            if (validPrefix && (!assistantSpeakingOrThinking || !own.contains(matched))) {
                return new ParsedCommand(Action.RESUME, matched, "");
            }
        }
        if (assistantPaused) {
            if (PAUSED_RESUME_TWINS.contains(core) || core.contains("devam") || core.contains("kaldigin yerden")) {
                return new ParsedCommand(Action.RESUME, core, "");
            }
        }

        // 3. PRIORITY THREE: SPEAK ("konuş", "anlat", ...)
        // Never fire bare "konus" on partial while assistant is speaking, because user may be saying "konusma"!
        boolean allowBareSpeak = !isPartial || (assistantPaused && !core.equals("konus"));
        if (EXPLICIT_SPEAK_EXACT.matcher(core).matches()) {
            if (allowBareSpeak || core.startsWith("konusabil") || core.equals("konussana") || core.equals("konusun")) {
                if (!assistantSpeakingOrThinking || !isExactEchoPhrase(norm, own)) {
                    return new ParsedCommand(Action.SPEAK, core, "");
                }
            }
        }
        if (!isPartial && assistantPaused) {
            if (PAUSED_SPEAK_TWINS.contains(core)) {
                return new ParsedCommand(Action.SPEAK, core, "");
            }
            if (core.startsWith("konus") && !core.startsWith("konusma") && core.split(" ").length <= 2) {
                return new ParsedCommand(Action.SPEAK, core, "");
            }
        }
        if (!isPartial) {
            Matcher speakWithRest = SPEAK_PREFIX_WITH_QUESTION.matcher(norm);
            if (speakWithRest.matches()) {
                String rest = speakWithRest.group(1).trim();
                if (!isOnlyFillers(rest)) {
                    return new ParsedCommand(Action.SPEAK, "konus", rest);
                }
            }
        }

        return ParsedCommand.none();
    }

    private static boolean isExactEchoPhrase(String norm, String own) {
        return !own.isEmpty() && norm.length() >= 4 && own.contains(norm);
    }

    private static boolean containsWord(String haystack, String word) {
        if (haystack.isEmpty() || word.isEmpty()) return false;
        return (" " + haystack + " ").contains(" " + word + " ");
    }

    private static boolean isOnlyFillers(String norm) {
        if (norm.isEmpty()) return true;
        for (String w : norm.split(" ")) {
            if (!FILLERS.contains(w)) return false;
        }
        return true;
    }

    private static String stripEdgeFillers(String norm) {
        String[] words = norm.split(" ");
        int start = 0;
        int end = words.length - 1;
        while (start <= end && FILLERS.contains(words[start])) start++;
        while (end >= start && FILLERS.contains(words[end])) end--;
        if (start > end) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = start; i <= end; i++) {
            if (i > start) sb.append(' ');
            sb.append(words[i]);
        }
        return sb.toString();
    }
}
