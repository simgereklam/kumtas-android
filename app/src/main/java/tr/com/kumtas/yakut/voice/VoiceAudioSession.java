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
 * Dual-mode Android audio session supporting:
 * 1) HW_DSP_VOIP (Default — WhatsApp / Google Meet / ChatGPT Voice / Gemini Live standard):
 *    Enables AudioManager.MODE_IN_COMMUNICATION + loudspeaker (or connected headset) routing +
 *    USAGE_VOICE_COMMUNICATION focus so the device's Qualcomm Hexagon DSP hardware echo canceller
 *    (AcousticEchoCanceler / dual-mic Fluence) removes Yakut's speaker voice at ~20-40ms delay.
 * 2) MEDIA_SW_AEC3 (Comparison / fallback mode):
 *    Keeps MODE_NORMAL + USAGE_MEDIA full-range speaker output for software Google WebRTC AEC3.
 */
public final class VoiceAudioSession {
    private static final String TAG = "YakutAudioSession";

    public enum AudioMode {
        HW_DSP_VOIP,
        MEDIA_SW_AEC3
    }

    private final AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private AudioMode currentMode = AudioMode.HW_DSP_VOIP;
    private boolean active;

    public VoiceAudioSession(Context context) {
        this.audioManager = (AudioManager) context.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
    }

    public synchronized AudioMode getMode() {
        return currentMode;
    }

    public synchronized boolean isHardwareDspMode() {
        return currentMode == AudioMode.HW_DSP_VOIP;
    }

    public synchronized void start() {
        start(currentMode);
    }

    public synchronized void start(AudioMode mode) {
        if (mode != null) {
            this.currentMode = mode;
        }
        if (audioManager == null) return;

        abandonAudioFocus();
        requestAudioFocus(this.currentMode);

        if (this.currentMode == AudioMode.HW_DSP_VOIP) {
            configureHardwareDspVoip();
        } else {
            configureMediaSoftwareAec();
        }
        active = true;
    }

    public synchronized void stop() {
        if (!active || audioManager == null) return;
        active = false;
        restoreNormalAudioRouting();
        abandonAudioFocus();
    }

    private void configureHardwareDspVoip() {
        try {
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            boolean routed = false;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                List<AudioDeviceInfo> devices = audioManager.getAvailableCommunicationDevices();
                AudioDeviceInfo externalHeadset = findExternalHeadset(devices);
                AudioDeviceInfo builtinSpeaker = findBuiltinSpeaker(devices);
                if (externalHeadset != null) {
                    routed = audioManager.setCommunicationDevice(externalHeadset);
                    Log.i(TAG, "HW_DSP_VOIP routed to external headset: type=" + externalHeadset.getType() + " ok=" + routed);
                } else if (builtinSpeaker != null) {
                    routed = audioManager.setCommunicationDevice(builtinSpeaker);
                    Log.i(TAG, "HW_DSP_VOIP routed to built-in speakerphone: ok=" + routed);
                }
            }

            if (!routed && !hasWiredOrBluetoothHeadsetLegacy()) {
                audioManager.setSpeakerphoneOn(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "HW_DSP_VOIP setup warning", e);
        }
        ensureHealthyStreamVolume(AudioManager.STREAM_VOICE_CALL, 0.60f, 0.82f);
    }

    private void configureMediaSoftwareAec() {
        restoreNormalAudioRouting();
        ensureHealthyStreamVolume(AudioManager.STREAM_MUSIC, 0.55f, 0.75f);
    }

    private void restoreNormalAudioRouting() {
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
            Log.w(TAG, "restoreNormalAudioRouting warning", e);
        }
    }

    private static AudioDeviceInfo findExternalHeadset(List<AudioDeviceInfo> devices) {
        if (devices == null) return null;
        for (AudioDeviceInfo d : devices) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
                return d;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return d;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                return d;
            }
        }
        return null;
    }

    private static AudioDeviceInfo findBuiltinSpeaker(List<AudioDeviceInfo> devices) {
        if (devices == null) return null;
        for (AudioDeviceInfo d : devices) {
            if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                return d;
            }
        }
        return null;
    }

    private boolean hasWiredOrBluetoothHeadsetLegacy() {
        try {
            AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (outputs == null) return false;
            for (AudioDeviceInfo d : outputs) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    return true;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Raises stream volume if it was turned very low, keeping Emel loud and clear
     * without driving the phone speaker amplifier into nonlinear clipping.
     */
    private void ensureHealthyStreamVolume(int streamType, float minRatio, float targetRatio) {
        try {
            int max = audioManager.getStreamMaxVolume(streamType);
            int cur = audioManager.getStreamVolume(streamType);
            if (max > 0 && cur < Math.round(max * minRatio)) {
                int target = Math.max(1, Math.min(max, Math.round(max * targetRatio)));
                audioManager.setStreamVolume(streamType, target, 0);
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureHealthyStreamVolume failed for stream " + streamType, e);
        }
    }

    private void requestAudioFocus(AudioMode mode) {
        try {
            int usage = (mode == AudioMode.HW_DSP_VOIP)
                    ? AudioAttributes.USAGE_VOICE_COMMUNICATION
                    : AudioAttributes.USAGE_MEDIA;
            int legacyStream = (mode == AudioMode.HW_DSP_VOIP)
                    ? AudioManager.STREAM_VOICE_CALL
                    : AudioManager.STREAM_MUSIC;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(change -> {})
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(null, legacyStream, AudioManager.AUDIOFOCUS_GAIN);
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
