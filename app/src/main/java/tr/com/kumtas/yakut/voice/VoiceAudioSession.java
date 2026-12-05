package tr.com.kumtas.yakut.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.util.Log;

import java.util.List;

/**
 * Full-duplex MODE_IN_COMMUNICATION session engineered for Xiaomi/Redmi & Android devices:
 * - Keeps Qualcomm/OEM hardware AcousticEchoCanceler (AEC) active so Yakut hears "dur"/"sus"
 *   cleanly over its own loudspeaker.
 * - Asserts BOTH API 31+ setCommunicationDevice(SPEAKER) and setSpeakerphoneOn(true) so MIUI
 *   never silently drops playback to the quiet earpiece.
 * - Keeps STREAM_VOICE_CALL at full loudness (100% if below 85%), paired with LoudnessEnhancer
 *   in VoicePlayer so Emel sounds loud and crisp.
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
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        } catch (Exception e) {
            Log.w(TAG, "setMode(MODE_IN_COMMUNICATION) failed", e);
        }
        routeSpeakerOutput();
        ensureLoudVoiceVolume();
        active = true;
    }

    public synchronized void reassertRouting() {
        if (!active || audioManager == null) return;
        try {
            if (audioManager.getMode() != AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            }
            routeSpeakerOutput();
        } catch (Exception e) {
            Log.w(TAG, "reassertRouting failed", e);
        }
    }

    public synchronized void stop() {
        if (!active || audioManager == null) return;
        active = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice();
            }
            audioManager.setSpeakerphoneOn(false);
            audioManager.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception e) {
            Log.w(TAG, "stop session failed", e);
        }
        abandonAudioFocus();
    }

    private void routeSpeakerOutput() {
        boolean wantSpeaker = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                List<AudioDeviceInfo> devices = audioManager.getAvailableCommunicationDevices();
                AudioDeviceInfo external = null;
                AudioDeviceInfo speaker = null;
                for (AudioDeviceInfo dev : devices) {
                    int type = dev.getType();
                    if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                            || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                            || type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                        external = dev;
                        break;
                    }
                    if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                        speaker = dev;
                    }
                }
                wantSpeaker = (external == null);
                AudioDeviceInfo chosen = external != null ? external : speaker;
                if (chosen != null) {
                    AudioDeviceInfo current = audioManager.getCommunicationDevice();
                    if (current == null || current.getId() != chosen.getId()) {
                        audioManager.setCommunicationDevice(chosen);
                    }
                }
                try {
                    if (audioManager.isSpeakerphoneOn() != wantSpeaker) {
                        audioManager.setSpeakerphoneOn(wantSpeaker);
                    }
                } catch (Exception ignored) {}
                return;
            } catch (Exception e) {
                Log.w(TAG, "API 31+ setCommunicationDevice fallback", e);
            }
        }
        wantSpeaker = !hasExternalHeadsetLegacy();
        try {
            if (audioManager.isSpeakerphoneOn() != wantSpeaker) {
                audioManager.setSpeakerphoneOn(wantSpeaker);
            }
        } catch (Exception e) {
            Log.w(TAG, "setSpeakerphoneOn failed", e);
        }
    }

    private boolean hasExternalHeadsetLegacy() {
        try {
            AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo dev : outputs) {
                int type = dev.getType();
                if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || type == AudioDeviceInfo.TYPE_USB_HEADSET
                        || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void ensureLoudVoiceVolume() {
        try {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL);
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL);
            if (cur < Math.round(max * 0.85f)) {
                audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max, 0);
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureLoudVoiceVolume failed", e);
        }
    }

    private void requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(change -> {})
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN);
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
