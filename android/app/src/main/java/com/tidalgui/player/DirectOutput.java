package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioMixerAttributes;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.RequiresApi;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * USB DAC Bit-Perfect Direct Output controller for Android 14+ (API 34+).
 *
 * <p>Uses {@link AudioManager#getSupportedMixerAttributes(AudioDeviceInfo)} and
 * {@link AudioManager#setPreferredMixerAttributes(AudioAttributes, AudioDeviceInfo, AudioMixerAttributes)}
 * with {@link AudioMixerAttributes#MIXER_BEHAVIOR_BIT_PERFECT} to bypass Android's 48 kHz SRC mixer
 * whenever a compatible USB DAC is connected.
 *
 * <p>Also coordinates with {@link AudioPeq} to bypass DSP effects while Direct Output is enabled,
 * because Android AudioFlinger disables Bit-Perfect output if any session AudioEffect is active.
 */
@UnstableApi
final class DirectOutput {

    static final String PREF_KEY = "direct_output_enabled";

    /** Pure value object for format selection, testable on JVM without Android framework classes. */
    static final class FormatCandidate {
        final int sampleRate;
        final int bitDepth;
        final boolean isFloat;
        final int channelCount;
        final int androidEncoding;
        final int channelMask;
        final int index;

        FormatCandidate(int sampleRate, int bitDepth, boolean isFloat, int channelCount,
                        int androidEncoding, int channelMask, int index) {
            this.sampleRate = sampleRate;
            this.bitDepth = bitDepth;
            this.isFloat = isFloat;
            this.channelCount = channelCount;
            this.androidEncoding = androidEncoding;
            this.channelMask = channelMask;
            this.index = index;
        }
    }

    /** Immutable snapshot of the current USB DAC / Bit-Perfect state for UI & remote reporting. */
    static final class Status {
        final boolean enabled;
        final boolean apiSupported;
        final boolean usbConnected;
        final String deviceName;
        final boolean dacSupportsBitPerfect;
        final boolean active;
        final int activeSampleRate;
        final int activeBitDepth;
        final String activeEncoding;
        final int requestedSampleRate;
        final String supportedRates;
        final String headline;
        final String detail;

        Status(boolean enabled, boolean apiSupported, boolean usbConnected, String deviceName,
               boolean dacSupportsBitPerfect, boolean active, int activeSampleRate, int activeBitDepth,
               String activeEncoding, int requestedSampleRate, String supportedRates,
               String headline, String detail) {
            this.enabled = enabled;
            this.apiSupported = apiSupported;
            this.usbConnected = usbConnected;
            this.deviceName = deviceName;
            this.dacSupportsBitPerfect = dacSupportsBitPerfect;
            this.active = active;
            this.activeSampleRate = activeSampleRate;
            this.activeBitDepth = activeBitDepth;
            this.activeEncoding = activeEncoding;
            this.requestedSampleRate = requestedSampleRate;
            this.supportedRates = supportedRates;
            this.headline = headline;
            this.detail = detail;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject()
                    .put("enabled", enabled)
                    .put("apiSupported", apiSupported)
                    .put("usbConnected", usbConnected)
                    .put("deviceName", deviceName)
                    .put("dacSupportsBitPerfect", dacSupportsBitPerfect)
                    .put("active", active)
                    .put("sampleRate", activeSampleRate)
                    .put("bitDepth", activeBitDepth)
                    .put("encoding", activeEncoding)
                    .put("supportedRates", supportedRates)
                    .put("headline", headline)
                    .put("detail", detail);
        }
    }

    private final Context appContext;
    private final AudioManager audioManager;
    private final Runnable onChanged;
    private final Object lock = new Object();
    private final AtomicLong revision = new AtomicLong(1);

    private volatile boolean enabled;
    private AudioDeviceCallback deviceCallback;
    private AudioDeviceInfo currentUsbDevice;
    private AudioDeviceInfo appliedUsbDevice;
    private boolean dacSupportsBitPerfect;
    private String supportedRatesSummary = "";
    private boolean active;
    private int activeSampleRate;
    private int activeBitDepth;
    private String activeEncodingLabel = "";
    private int lastRequestedSampleRate;
    private int lastRequestedBitDepth;
    private boolean lastRequestedFloat;
    private int lastRequestedChannels;
    private String fallbackReason = "";

    DirectOutput(Context context, Runnable onChanged) {
        this.appContext = context.getApplicationContext();
        this.audioManager = appContext.getSystemService(AudioManager.class);
        this.onChanged = onChanged;
        this.enabled = isEnabled(appContext);
        refreshUsbDeviceLocked();
        registerDeviceMonitor();
    }

    static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences("tidal", Context.MODE_PRIVATE);
        return sp.getBoolean(PREF_KEY, false);
    }

    /** True when Direct Output is switched on and DSP effects (like PEQ) must be bypassed. */
    static boolean shouldBypassDsp(Context ctx) {
        return isEnabled(ctx);
    }

    long revision() {
        return revision.get();
    }

    boolean isEnabled() {
        return enabled;
    }

    /** Currently connected USB DAC, or null if none is attached. */
    AudioDeviceInfo connectedUsbDevice() {
        synchronized (lock) {
            return currentUsbDevice;
        }
    }

    void setEnabled(boolean enable) {
        appContext.getSharedPreferences("tidal", Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_KEY, enable).apply();
        synchronized (lock) {
            this.enabled = enable;
            refreshUsbDeviceLocked();
            if (!enable) {
                clearAppliedMixerLocked();
                fallbackReason = "";
            } else if (lastRequestedSampleRate > 0) {
                negotiateLocked(lastRequestedSampleRate, lastRequestedBitDepth, lastRequestedFloat, lastRequestedChannels);
            }
        }
        bumpAndNotify();
    }

    /**
     * Called synchronously inside {@link androidx.media3.exoplayer.audio.ForwardingAudioSink#configure}
     * right BEFORE ExoPlayer constructs the {@link android.media.AudioTrack}.
     *
     * <p>Negotiating {@code MIXER_BEHAVIOR_BIT_PERFECT} here ensures the very first AudioTrack created
     * for each track / sample-rate switch opens directly in Bit-Perfect mode without SRC.
     */
    void prepareForFormat(Format inputFormat) {
        if (inputFormat == null) return;
        int sampleRate = inputFormat.sampleRate;
        int channels = inputFormat.channelCount > 0 ? inputFormat.channelCount : 2;
        int bitDepth = bitDepthFromExoEncoding(inputFormat.pcmEncoding);
        boolean isFloat = inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT;
        if (sampleRate <= 0) return;

        boolean changedState;
        synchronized (lock) {
            boolean prevActive = active;
            int prevRate = activeSampleRate;
            int prevDepth = activeBitDepth;
            String prevReason = fallbackReason;

            lastRequestedSampleRate = sampleRate;
            lastRequestedBitDepth = bitDepth;
            lastRequestedFloat = isFloat;
            lastRequestedChannels = channels;

            refreshUsbDeviceLocked();
            if (enabled) {
                negotiateLocked(sampleRate, bitDepth, isFloat, channels);
            } else {
                clearAppliedMixerLocked();
                fallbackReason = "";
            }
            changedState = (prevActive != active)
                    || (prevRate != activeSampleRate)
                    || (prevDepth != activeBitDepth)
                    || !prevReason.equals(fallbackReason);
        }
        if (changedState) bumpAndNotify();
    }

    /** Resets per-track active negotiation when playback stops or audio track is released. */
    void onPlaybackIdle() {
        synchronized (lock) {
            lastRequestedSampleRate = 0;
            lastRequestedBitDepth = 0;
            lastRequestedChannels = 0;
            fallbackReason = "";
            if (!enabled) {
                clearAppliedMixerLocked();
            }
        }
        bumpAndNotify();
    }

    void release() {
        if (audioManager != null && deviceCallback != null) {
            try {
                audioManager.unregisterAudioDeviceCallback(deviceCallback);
            } catch (RuntimeException ignored) {}
            deviceCallback = null;
        }
        synchronized (lock) {
            clearAppliedMixerLocked();
            currentUsbDevice = null;
        }
    }

    Status status() {
        synchronized (lock) {
            boolean apiOk = Build.VERSION.SDK_INT >= 34;
            boolean usb = currentUsbDevice != null;
            String devName = usb ? deviceDisplayName(currentUsbDevice) : "";
            String headline;
            String detail;

            if (!enabled) {
                headline = "未开启";
                if (usb && apiOk && dacSupportsBitPerfect) {
                    detail = "已检测到 USB DAC（" + devName + "），支持 Bit-Perfect 源码直通。";
                } else if (usb) {
                    detail = "已检测到 USB DAC（" + devName + "）。";
                } else {
                    detail = "开启后接入 USB DAC 可绕过系统 48 kHz 重采样（需 Android 14+）。";
                }
            } else if (!apiOk) {
                headline = "已旁路 PEQ（需 Android 14+）";
                detail = "当前为 Android " + Build.VERSION.RELEASE + "，系统未提供原生 USB Bit-Perfect API；已自动旁路 PEQ 音效，保持纯正音轨输出。";
            } else if (!usb) {
                headline = "等待接入 USB DAC";
                detail = "已开启源码直通并旁路 PEQ；插入支持 Bit-Perfect 的 USB DAC/小尾巴 后将自动按原采样率锁定。";
            } else if (!dacSupportsBitPerfect) {
                headline = "设备未开放直通接口";
                detail = "已连接 " + devName + "，但当前系统/DAC 未上报 Bit-Perfect Mixer 属性；已自动旁路 PEQ，使用原生音轨输出。";
            } else if (active && activeSampleRate > 0) {
                headline = "Bit-Perfect 源码直通";
                String fmt = formatRate(activeSampleRate)
                        + (activeBitDepth > 0 ? " / " + activeBitDepth + "-bit" : "")
                        + (activeEncodingLabel.isEmpty() ? "" : " (" + activeEncodingLabel + ")");
                detail = "已绕过 Android SRC · " + fmt + " → " + devName + "（PEQ 已自动旁路）";
            } else if (!fallbackReason.isEmpty()) {
                headline = "已回退系统音轨";
                detail = fallbackReason;
            } else {
                headline = "USB DAC 直通就绪";
                detail = "已锁定 " + devName
                        + (supportedRatesSummary.isEmpty() ? "" : "（支持 " + supportedRatesSummary + "）")
                        + "，开始播放后按曲目原采样率自动切换。";
            }

            return new Status(
                    enabled, apiOk, usb, devName, dacSupportsBitPerfect, active,
                    activeSampleRate, activeBitDepth, activeEncodingLabel,
                    lastRequestedSampleRate, supportedRatesSummary, headline, detail
            );
        }
    }

    /** Produces a full multi-line diagnostic report of all connected output devices & USB Bit-Perfect modes. */
    String diagnosticReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("Android 版本：").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("原生 Bit-Perfect 接口：")
                .append(Build.VERSION.SDK_INT >= 34 ? "支持 (Android 14+)" : "不支持（需 Android 14+）")
                .append("\n");
        Status st = status();
        sb.append("当前状态：").append(st.headline).append("\n");
        sb.append("说明：").append(st.detail).append("\n");

        if (audioManager == null) return sb.toString();
        AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (outputs == null || outputs.length == 0) {
            sb.append("\n未检测到音频输出设备。");
            return sb.toString();
        }
        sb.append("\n已检测到输出设备（").append(outputs.length).append("）：\n");
        for (AudioDeviceInfo dev : outputs) {
            boolean isUsb = isUsbOutput(dev);
            sb.append("• ").append(deviceDisplayName(dev))
                    .append(" [").append(deviceTypeLabel(dev.getType())).append("]");
            if (isUsb) sb.append(" ★USB");
            sb.append("\n");
            int[] rates = dev.getSampleRates();
            if (rates != null && rates.length > 0) {
                sb.append("   设备采样率：").append(formatRatesArray(rates)).append("\n");
            }
            if (Build.VERSION.SDK_INT >= 34) {
                appendApi34MixerReport(sb, dev);
            }
        }
        return sb.toString().trim();
    }

    private void registerDeviceMonitor() {
        if (audioManager == null) return;
        deviceCallback = new AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                handleDeviceTopologyChanged();
            }

            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                handleDeviceTopologyChanged();
            }
        };
        try {
            audioManager.registerAudioDeviceCallback(deviceCallback, new Handler(Looper.getMainLooper()));
        } catch (RuntimeException ignored) {
            deviceCallback = null;
        }
    }

    private void handleDeviceTopologyChanged() {
        synchronized (lock) {
            AudioDeviceInfo previous = currentUsbDevice;
            refreshUsbDeviceLocked();
            if (currentUsbDevice == null) {
                clearAppliedMixerLocked();
                fallbackReason = "";
            } else if (enabled) {
                boolean switched = previous == null || previous.getId() != currentUsbDevice.getId();
                if (switched) {
                    clearAppliedMixerLocked();
                }
                if (lastRequestedSampleRate > 0) {
                    negotiateLocked(lastRequestedSampleRate, lastRequestedBitDepth, lastRequestedFloat, lastRequestedChannels);
                }
            }
        }
        bumpAndNotify();
    }

    private void refreshUsbDeviceLocked() {
        if (audioManager == null) {
            currentUsbDevice = null;
            dacSupportsBitPerfect = false;
            supportedRatesSummary = "";
            return;
        }
        AudioDeviceInfo found = null;
        AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (outputs != null) {
            for (AudioDeviceInfo dev : outputs) {
                if (isUsbOutput(dev)) {
                    found = dev;
                    // Prefer dedicated USB DAC (TYPE_USB_DEVICE) over USB headset if both exist.
                    if (dev.getType() == AudioDeviceInfo.TYPE_USB_DEVICE) break;
                }
            }
        }
        currentUsbDevice = found;
        if (found == null) {
            dacSupportsBitPerfect = false;
            supportedRatesSummary = "";
            return;
        }
        if (Build.VERSION.SDK_INT >= 34) {
            inspectApi34CapabilitiesLocked(found);
        } else {
            dacSupportsBitPerfect = false;
            supportedRatesSummary = formatRatesArray(found.getSampleRates());
        }
    }

    private void negotiateLocked(int sampleRate, int bitDepth, boolean isFloat, int channels) {
        if (Build.VERSION.SDK_INT < 34 || audioManager == null || currentUsbDevice == null) {
            active = false;
            activeSampleRate = 0;
            activeBitDepth = 0;
            activeEncodingLabel = "";
            return;
        }
        negotiateApi34Locked(currentUsbDevice, sampleRate, bitDepth, isFloat, channels);
    }

    private void clearAppliedMixerLocked() {
        if (Build.VERSION.SDK_INT >= 34 && audioManager != null && appliedUsbDevice != null) {
            clearApi34MixerLocked(appliedUsbDevice);
        }
        appliedUsbDevice = null;
        active = false;
        activeSampleRate = 0;
        activeBitDepth = 0;
        activeEncodingLabel = "";
    }

    private void bumpAndNotify() {
        revision.incrementAndGet();
        if (onChanged != null) {
            onChanged.run();
        }
    }

    // ─── Android 14+ (API 34+) Isolated Framework Calls ─────────────────────

    @RequiresApi(34)
    private static AudioAttributes musicAttributes() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
    }

    @RequiresApi(34)
    private void inspectApi34CapabilitiesLocked(AudioDeviceInfo device) {
        try {
            List<AudioMixerAttributes> attrs = audioManager.getSupportedMixerAttributes(device);
            Set<Integer> bpRates = new LinkedHashSet<>();
            for (AudioMixerAttributes attr : attrs) {
                if (attr.getMixerBehavior() != AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) continue;
                AudioFormat fmt = attr.getFormat();
                if (fmt != null && fmt.getSampleRate() > 0) {
                    bpRates.add(fmt.getSampleRate());
                }
            }
            dacSupportsBitPerfect = !bpRates.isEmpty();
            List<Integer> sorted = new ArrayList<>(bpRates);
            Collections.sort(sorted);
            supportedRatesSummary = formatRatesList(sorted);
        } catch (Throwable ignored) {
            dacSupportsBitPerfect = false;
            supportedRatesSummary = formatRatesArray(device.getSampleRates());
        }
    }

    @RequiresApi(34)
    private void negotiateApi34Locked(AudioDeviceInfo device, int sampleRate, int bitDepth, boolean isFloat, int channels) {
        try {
            List<AudioMixerAttributes> supported = audioManager.getSupportedMixerAttributes(device);
            List<AudioMixerAttributes> bitPerfectAttrs = new ArrayList<>();
            List<FormatCandidate> candidates = new ArrayList<>();
            for (AudioMixerAttributes attr : supported) {
                if (attr.getMixerBehavior() != AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) continue;
                AudioFormat fmt = attr.getFormat();
                if (fmt == null) continue;
                int enc = fmt.getEncoding();
                int depth = bitDepthFromAndroidEncoding(enc);
                int idx = bitPerfectAttrs.size();
                bitPerfectAttrs.add(attr);
                candidates.add(new FormatCandidate(
                        fmt.getSampleRate(),
                        depth,
                        enc == AudioFormat.ENCODING_PCM_FLOAT,
                        fmt.getChannelCount(),
                        enc,
                        fmt.getChannelMask(),
                        idx
                ));
            }
            dacSupportsBitPerfect = !candidates.isEmpty();
            if (candidates.isEmpty()) {
                clearAppliedMixerLocked();
                fallbackReason = "";
                return;
            }

            FormatCandidate chosen = selectBestCandidate(candidates, sampleRate, bitDepth, isFloat, channels);
            if (chosen == null) {
                clearAppliedMixerLocked();
                fallbackReason = String.format(Locale.ROOT,
                        "%s 不支持 %s Bit-Perfect 直通（支持：%s），已平滑回退系统音轨。",
                        deviceDisplayName(device), formatRate(sampleRate),
                        supportedRatesSummary.isEmpty() ? "未知" : supportedRatesSummary);
                return;
            }

            AudioAttributes mediaAttrs = musicAttributes();
            if (appliedUsbDevice != null && appliedUsbDevice.getId() != device.getId()) {
                clearApi34MixerLocked(appliedUsbDevice);
            }
            AudioMixerAttributes targetAttr = bitPerfectAttrs.get(chosen.index);
            boolean ok = audioManager.setPreferredMixerAttributes(mediaAttrs, device, targetAttr);
            if (ok) {
                appliedUsbDevice = device;
                active = true;
                activeSampleRate = chosen.sampleRate;
                activeBitDepth = chosen.bitDepth;
                activeEncodingLabel = androidEncodingLabel(chosen.androidEncoding);
                fallbackReason = "";
            } else {
                clearAppliedMixerLocked();
                fallbackReason = "系统拒绝了 " + deviceDisplayName(device) + " 的 Bit-Perfect 请求，已回退系统音轨。";
            }
        } catch (Throwable err) {
            clearAppliedMixerLocked();
            fallbackReason = "Bit-Perfect 协商异常（" + err.getClass().getSimpleName() + "），已回退系统音轨。";
        }
    }

    @RequiresApi(34)
    private void clearApi34MixerLocked(AudioDeviceInfo device) {
        try {
            audioManager.clearPreferredMixerAttributes(musicAttributes(), device);
        } catch (Throwable ignored) {}
    }

    @RequiresApi(34)
    private void appendApi34MixerReport(StringBuilder sb, AudioDeviceInfo device) {
        try {
            List<AudioMixerAttributes> attrs = audioManager.getSupportedMixerAttributes(device);
            List<String> bpEntries = new ArrayList<>();
            for (AudioMixerAttributes a : attrs) {
                if (a.getMixerBehavior() != AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) continue;
                AudioFormat f = a.getFormat();
                if (f == null) continue;
                bpEntries.add(formatRate(f.getSampleRate()) + "/" + androidEncodingLabel(f.getEncoding()));
            }
            if (!bpEntries.isEmpty()) {
                sb.append("   Bit-Perfect 直通规格：").append(joinStrings(bpEntries, ", ")).append("\n");
            } else if (isUsbOutput(device)) {
                sb.append("   Bit-Perfect 直通规格：未上报（ROM 或 DAC 未开放）\n");
            }
        } catch (Throwable ignored) {}
    }

    // ─── Pure Matching & Formatting Helpers (Unit-Tested on JVM) ────────────

    /**
     * Picks the highest-fidelity Bit-Perfect candidate for the track's decoded PCM format.
     *
     * <p>Rules:
     * <ul>
     *   <li>Sample rate MUST match {@code targetSampleRate} exactly (no SRC resampling).</li>
     *   <li>Channel count matches {@code targetChannels} (or stereo fallback for mono sources).</li>
     *   <li>Prefers exact bit-depth + integer/float match, then smallest lossless wider container
     *       (e.g. 16-bit source → 24-bit or 32-bit DAC slot is bit-exact via zero-padding),
     *       and only accepts a narrower container if no lossless slot exists.</li>
     * </ul>
     */
    static FormatCandidate selectBestCandidate(
            List<FormatCandidate> candidates,
            int targetSampleRate,
            int targetBitDepth,
            boolean preferFloat,
            int targetChannels) {
        if (candidates == null || candidates.isEmpty() || targetSampleRate <= 0) return null;
        int wantedDepth = targetBitDepth > 0 ? targetBitDepth : 16;
        int wantedChannels = targetChannels > 0 ? targetChannels : 2;

        FormatCandidate best = null;
        int bestScore = Integer.MIN_VALUE;
        for (FormatCandidate c : candidates) {
            if (c.sampleRate != targetSampleRate) continue;
            int score = 0;

            // Channel matching
            if (c.channelCount == wantedChannels) {
                score += 1000;
            } else if (wantedChannels == 1 && c.channelCount == 2) {
                score += 600;
            } else if (c.channelCount > wantedChannels) {
                score += 300;
            } else {
                continue; // Never drop channels
            }

            // Bit depth matching (exact > lossless wider > narrower)
            int cDepth = c.bitDepth > 0 ? c.bitDepth : 16;
            if (cDepth == wantedDepth) {
                score += 500;
                if (c.isFloat == preferFloat) score += 80;
            } else if (cDepth > wantedDepth) {
                // Zero-padded lossless container (prefer smallest sufficient container, e.g. 24 over 32 for 16-bit)
                score += 400 - (cDepth - wantedDepth);
                if (!c.isFloat) score += 20; // Integer PCM preferred over float for USB DACs
            } else {
                // Avoid truncating 24/32-bit unless DAC only supports 16-bit at this sample rate
                score += 100 - (wantedDepth - cDepth);
            }

            if (score > bestScore) {
                bestScore = score;
                best = c;
            }
        }
        return best;
    }

    static int bitDepthFromExoEncoding(int exoEncoding) {
        switch (exoEncoding) {
            case C.ENCODING_PCM_8BIT:
                return 8;
            case C.ENCODING_PCM_16BIT:
            case C.ENCODING_PCM_16BIT_BIG_ENDIAN:
                return 16;
            case C.ENCODING_PCM_24BIT:
            case C.ENCODING_PCM_24BIT_BIG_ENDIAN:
                return 24;
            case C.ENCODING_PCM_32BIT:
            case C.ENCODING_PCM_32BIT_BIG_ENDIAN:
            case C.ENCODING_PCM_FLOAT:
                return 32;
            default:
                return 0;
        }
    }

    static int bitDepthFromAndroidEncoding(int androidEncoding) {
        // Use numeric fallbacks for API 31 constants so this is safe on minSdk 23 and JVM tests.
        switch (androidEncoding) {
            case 3: // AudioFormat.ENCODING_PCM_8BIT
                return 8;
            case 2: // AudioFormat.ENCODING_PCM_16BIT
                return 16;
            case 21: // AudioFormat.ENCODING_PCM_24BIT_PACKED
                return 24;
            case 22: // AudioFormat.ENCODING_PCM_32BIT
            case 4:  // AudioFormat.ENCODING_PCM_FLOAT
                return 32;
            default:
                return 0;
        }
    }

    static String androidEncodingLabel(int androidEncoding) {
        switch (androidEncoding) {
            case 2: return "PCM 16-bit";
            case 21: return "PCM 24-bit";
            case 22: return "PCM 32-bit";
            case 4: return "PCM Float";
            case 3: return "PCM 8-bit";
            default: return "PCM";
        }
    }

    static boolean isUsbOutput(AudioDeviceInfo dev) {
        if (dev == null || !dev.isSink()) return false;
        int type = dev.getType();
        return type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY;
    }

    static String deviceDisplayName(AudioDeviceInfo dev) {
        if (dev == null) return "未知设备";
        CharSequence product = dev.getProductName();
        String name = product == null ? "" : product.toString().trim();
        return name.isEmpty() ? deviceTypeLabel(dev.getType()) : name;
    }

    static String deviceTypeLabel(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB DAC";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB 耳机/小尾巴";
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return "USB 音频附件";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "3.5mm 有线耳机";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "有线耳麦";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "内置扬声器";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "蓝牙 A2DP";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            default: return "音频输出 (" + type + ")";
        }
    }

    static String formatRate(int hz) {
        if (hz <= 0) return "未知";
        if (hz % 1000 == 0) return String.format(Locale.ROOT, "%d kHz", hz / 1000);
        return String.format(Locale.ROOT, "%.1f kHz", hz / 1000.0);
    }

    private static String formatRatesArray(int[] rates) {
        if (rates == null || rates.length == 0) return "";
        List<Integer> list = new ArrayList<>(rates.length);
        for (int r : rates) {
            if (r > 0 && !list.contains(r)) list.add(r);
        }
        Collections.sort(list);
        return formatRatesList(list);
    }

    private static String formatRatesList(List<Integer> sortedRates) {
        if (sortedRates == null || sortedRates.isEmpty()) return "";
        List<String> parts = new ArrayList<>(sortedRates.size());
        for (int r : sortedRates) {
            parts.add(formatRate(r));
        }
        return joinStrings(parts, " / ");
    }

    private static String joinStrings(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }
}
