package tr.com.kumtas.yakut.voice;

import org.junit.Test;

import java.util.List;

import tr.com.kumtas.yakut.ConversationController;

import static org.junit.Assert.*;

public class CommandParserTest {

    @Test
    public void recognizesSusAndDurWithPunctuationAndFillers() {
        String[] stops = {
                "sus", "Sus.", "SUS!", "susun", "sussana", "yakut sus",
                "tamam sus lütfen", "bi sus", "konuşma", "konuşmayı kes",
                "dur", "Dur.", "durun", "dur bi", "yakut dur", "bi saniye", "bekle"
        };
        for (String phrase : stops) {
            CommandParser.ParsedCommand cmd = CommandParser.parse(phrase, true, true, false, "Kentsel dönüşüm süreci hakkında bilgi veriyorum.");
            assertEquals("Expected PAUSE_STOP for: " + phrase, CommandParser.Action.PAUSE_STOP, cmd.action);
        }
    }

    @Test
    public void recognizesPhoneticTwinsOnlyDuringPlayback() {
        CommandParser.ParsedCommand whileSpeaking = CommandParser.parse(
                "su", true, true, false, "Kentsel dönüşüm projeleri devam ediyor.");
        assertEquals(CommandParser.Action.PAUSE_STOP, whileSpeaking.action);

        CommandParser.ParsedCommand whileIdle = CommandParser.parse(
                "su", false, false, false, "");
        assertEquals(CommandParser.Action.NONE, whileIdle.action);

        CommandParser.ParsedCommand inQuestion = CommandParser.parse(
                "su tesisatı yenileniyor mu", false, false, false, "");
        assertEquals(CommandParser.Action.NONE, inQuestion.action);
    }

    @Test
    public void extractsStopCommandAppendedToSelfEcho() {
        String own = "Kentsel dönüşüm süreci öncelikle bina tespiti ile başlar.";
        CommandParser.ParsedCommand cmd = CommandParser.parse(
                "kentsel dönüşüm süreci sus", true, true, false, own);
        assertEquals(CommandParser.Action.PAUSE_STOP, cmd.action);

        CommandParser.ParsedCommand durCmd = CommandParser.parse(
                "bina tespiti ile başlar dur", true, true, false, own);
        assertEquals(CommandParser.Action.PAUSE_STOP, durCmd.action);
    }

    @Test
    public void recognizesDevamEtInPausedAndNormalStates() {
        String[] resumes = {
                "devam et", "Devam et.", "yakut devam et", "tamam devam et",
                "devam edin", "kaldığın yerden devam et", "devam"
        };
        for (String phrase : resumes) {
            CommandParser.ParsedCommand cmd = CommandParser.parse(phrase, true, false, true, "");
            assertEquals("Expected RESUME for: " + phrase, CommandParser.Action.RESUME, cmd.action);
        }
    }

    @Test
    public void recognizesKonusWithoutHijackingKonusma() {
        // Partial "konuş" while assistant is speaking must wait so "konuşma" can finish cleanly.
        CommandParser.ParsedCommand partialWhileSpeaking = CommandParser.parse(
                "konuş", true, true, false, "Merhaba size yardımcı olayım.");
        assertEquals(CommandParser.Action.NONE, partialWhileSpeaking.action);

        // Once "konuşma" arrives, it must immediately pause/stop.
        CommandParser.ParsedCommand konusma = CommandParser.parse(
                "konuşma", true, true, false, "Merhaba size yardımcı olayım.");
        assertEquals(CommandParser.Action.PAUSE_STOP, konusma.action);

        // Final "konuş" while paused or idle triggers SPEAK.
        CommandParser.ParsedCommand finalKonus = CommandParser.parse(
                "Konuş.", false, false, true, "");
        assertEquals(CommandParser.Action.SPEAK, finalKonus.action);
        assertEquals("", finalKonus.remainder);

        // "konuş <question>" unmutes and carries the follow-up question.
        CommandParser.ParsedCommand konusQuestion = CommandParser.parse(
                "yakut konuş İstanbulda hava nasıl", false, false, true, "");
        assertEquals(CommandParser.Action.SPEAK, konusQuestion.action);
        assertEquals("istanbulda hava nasil", konusQuestion.remainder);
    }

    @Test
    public void detectsSelfEchoAndWhisperHallucinations() {
        String own = "Kumtaş İnşaat 2004 yılından beri İstanbul ve Bursa'da projeler yürütmektedir.";
        assertTrue(CommandParser.isLikelySelfEcho("Kumtaş İnşaat 2004 yılından beri", own));
        assertFalse(CommandParser.isLikelySelfEcho("Ofisiniz Bahçelievler'de mi?", own));

        assertTrue(CommandParser.isWhisperHallucination("İzlediğiniz için teşekkür ederim."));
        assertFalse(CommandParser.isWhisperHallucination("Kentsel dönüşüm ne kadar sürer?"));
    }

    @Test
    public void splitsSentencesNaturallyForStreamingTts() {
        String reply = "Merhaba. Kentsel dönüşüm süreci ilk olarak riskli yapı tespiti ile başlar. Ardından proje ve sözleşme hazırlanır. Son aşamada yeni binanız teslim edilir.";
        List<String> chunks = ConversationController.splitIntoNaturalSentences(reply);
        assertTrue(chunks.size() >= 2 && chunks.size() <= 4);
        assertTrue(chunks.get(0).startsWith("Merhaba."));
        assertEquals("devam et", CommandParser.normalize("devam_et"));
        assertEquals("sus playback", CommandParser.normalize("sus_playback"));
        assertEquals("konus", CommandParser.normalize("konus"));
        assertEquals(CommandParser.Action.PAUSE_STOP,
                CommandParser.parse("şşş", false, true, false, "Merhaba size yardımcı olayım.").action);
        assertEquals(CommandParser.Action.PAUSE_STOP,
                CommandParser.parse("Sus kentsel dönüşüm projeleri", false, true, false, "Kentsel dönüşüm projeleri hakkında bilgi veriyorum.").action);
        assertEquals(CommandParser.Action.PAUSE_STOP,
                CommandParser.parse("kentsel dönüşüm sus projeleri", false, true, false, "Kentsel dönüşüm projeleri hakkında bilgi veriyorum.").action);
    }
}
