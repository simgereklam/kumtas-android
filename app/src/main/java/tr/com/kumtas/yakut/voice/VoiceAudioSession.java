package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.util.Log;

/**
 * Clean MODE_NORMAL + USAGE_MEDIA audio session engineered for software WebRTC AEC3 on Android
 * (especially Xiaomi/Redmi MIUI/HyperOS devices where MODE_IN_COMMUNICATION VoIP HAL muffles
 * far-field microphones and produces quiet, distorted speaker output).
 *
 * - Keeps MODE_NORMAL so USAGE_MEDIA plays at full crisp speaker loudness.
 * - Avoids hardware LoudnessEnhancer or 100%-amp clipping so the speaker-to-mic echo stays linear
 *   and Google WebRTC AEC3 achieves 20-30 dB echo cancellation (ERLE).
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice();
            }
            if (audioManager.isSpeakerphoneOn()) {
                audioManager.setSpeakerphoneOn(false);
            }
            if (audioManager.getMode() != AudioManager.MODE_NORMAL) {
                audioManager.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Exception e) {
            Log.w(TAG, "MODE_NORMAL setup warning", e);
        }
        ensureHealthyMediaVolume();
        active = true;
    }

    public synchronized void stop() {
        if (!active || audioManager == null) return;
        active = false;
        abandonAudioFocus();
    }

    /**
     * Raises STREAM_MUSIC to ~75% if it was turned very low, keeping Emel loud and clear
     * without driving the phone speaker amplifier into nonlinear clipping.
     */
    private void ensureHealthyMediaVolume() {
        try {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (max > 0 && cur < Math.round(max * 0.55f)) {
                int target = Math.max(1, Math.min(max, Math.round(max * 0.75f)));
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureHealthyMediaVolume failed", e);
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
