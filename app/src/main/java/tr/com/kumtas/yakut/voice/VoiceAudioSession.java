package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.util.Log;

/**
 * Clean media-mode audio session using AudioManager.MODE_NORMAL + STREAM_MUSIC.
 *
 * Avoids MODE_IN_COMMUNICATION / STREAM_VOICE_CALL which causes quiet/tinny output
 * and VoIP far-field mic attenuation on Xiaomi/Redmi MIUI & HyperOS devices.
 */
public final class VoiceAudioSession {
    private static final String TAG = "YakutAudioSession";

    private final AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean active;

    public VoiceAudioSession(Context context) {
        this.audioManager = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
    }

    public synchronized void start() {
        if (audioManager == null) return;
        requestAudioFocus();
        try {
            if (audioManager.getMode() != AudioManager.MODE_NORMAL) {
                audioManager.setMode(AudioManager.MODE_NORMAL);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice();
            } else {
                audioManager.setSpeakerphoneOn(false);
            }
        } catch (Exception e) {
            Log.w(TAG, "setMode(MODE_NORMAL) failed", e);
        }
        ensureAudibleMediaVolume();
        active = true;
    }

    public synchronized void stop() {
        if (!active || audioManager == null) return;
        active = false;
        abandonAudioFocus();
    }

    private void ensureAudibleMediaVolume() {
        try {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            int comfortableTarget = Math.max(1, Math.round(max * 0.80f));
            if (cur < Math.round(max * 0.65f)) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, comfortableTarget, 0);
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureAudibleMediaVolume failed", e);
        }
    }

    private void requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(change -> {})
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception e) {
            Log.w(TAG, "requestAudioFocus failed", e);
        }
    }

    private void abandonAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
                focusRequest = null;
            } else {
                audioManager.abandonAudioFocus(null);
            }
        } catch (Exception ignored) {}
    }
}
