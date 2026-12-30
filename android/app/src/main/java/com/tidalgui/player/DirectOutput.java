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
import androidx.media3.exoplayer.audio.AudioSink;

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
    static final int AUTO_DEVICE_ID = -1;

    /** Split callbacks so format negotiation never triggers a redundant stop/prepare/seek stutter. */
    interface Listener {
        /** USB DAC hotplug, toggle change, or user output-device selection: AudioTrack rebind needed. */
        void onTopologyOrToggleChanged();
        /** Per-track format negotiated or verified on AudioTrack init: UI &amp; DSP refresh only. */
        void onFormatNegotiated();
    }

    /** A selectable local hardware audio output device for the Now Playing output picker. */
    static final class OutputDeviceOption {
        final int id;
        final int type;
        final String name;
        final String typeLabel;
        final boolean isUsb;
        final boolean supportsBitPerfect;
        final String ratesSummary;
        final AudioDeviceInfo device;

        OutputDeviceOption(int id, int type, String name, String typeLabel, boolean isUsb,
                           boolean supportsBitPerfect, String ratesSummary, AudioDeviceInfo device) {
            this.id = id;
            this.type = type;
            this.name = name;
            this.typeLabel = typeLabel;
            this.isUsb = isUsb;
            this.supportsBitPerfect = supportsBitPerfect;
            this.ratesSummary = ratesSummary;
            this.device = device;
        }
    }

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
    private final Listener listener;
    private final Object lock = new Object();
    private final AtomicLong revision = new AtomicLong(1);

    private volatile boolean enabled;
    private AudioDeviceCallback deviceCallback;
    private int preferredDeviceId = AUTO_DEVICE_ID;
    private AudioDeviceInfo selectedOutputDevice;
    private AudioDeviceInfo currentUsbDevice;
    private AudioDeviceInfo appliedUsbDevice;
    private boolean dacSupportsBitPerfect;
    private String supportedRatesSummary = "";
    private boolean active;
    private boolean pendingBitPerfect;
    private int negotiatedSampleRate;
    private int negotiatedBitDepth;
    private int negotiatedAndroidEncoding;
    private int activeSampleRate;
    private int activeBitDepth;
    private String activeEncodingLabel = "";
    private int lastRequestedSampleRate;
    private int lastRequestedBitDepth;
    private boolean lastRequestedFloat;
    private int lastRequestedChannels;
    private String fallbackReason = "";

    DirectOutput(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.audioManager = appContext.getSystemService(AudioManager.class);
        this.listener = listener;
        this.enabled = isEnabled(appContext);
        refreshUsbDeviceLocked();
        registerDeviceMonitor();
    }

    static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences("tidal", Context.MODE_PRIVATE);
        return sp.getBoolean(PREF_KEY, false);
    }

    /**
     * True ONLY when an active (or currently negotiating) Bit-Perfect USB DAC route is engaged,
     * NOT whenever the preference toggle is merely checked on Bluetooth, 3.5mm, or built-in speaker.
     */
    static boolean shouldBypassDsp(Context ctx) {
        PlaybackService svc = PlaybackService.activeInstance;
        if (svc != null && svc.directOutput != null) {
            return svc.directOutput.isBypassingDsp();
        }
        return false;
    }

    /** Pure decision function for DSP bypass (unit-tested on JVM). */
    static boolean shouldBypassDspForRoute(
            boolean enabled,
            boolean active,
            boolean pendingBitPerfect,
            boolean usbConnected,
            boolean dacSupportsBitPerfect,
            boolean pinnedNonUsb,
            boolean hasFallback) {
        if (!enabled || pinnedNonUsb) return false;
        if (active || pendingBitPerfect) return true;
        return usbConnected && dacSupportsBitPerfect && !hasFallback;
    }

    boolean isBypassingDsp() {
        synchronized (lock) {
            boolean pinnedNonUsb = selectedOutputDevice != null && !isUsbOutput(selectedOutputDevice);
            return shouldBypassDspForRoute(
                    enabled, active, pendingBitPerfect,
                    currentUsbDevice != null, dacSupportsBitPerfect,
                    pinnedNonUsb, !fallbackReason.isEmpty());
        }
    }

    boolean isActiveOrPending() {
        synchronized (lock) {
            return active || pendingBitPerfect;
        }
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

    /**
     * Resolves the {@link AudioDeviceInfo} that ExoPlayer should route to via
     * {@code player.setPreferredAudioDevice(...)}. Returns {@code null} for system auto-routing.
     */
    AudioDeviceInfo resolvePreferredAudioDevice() {
        synchronized (lock) {
            if (selectedOutputDevice != null) return selectedOutputDevice;
            return enabled ? currentUsbDevice : null;
        }
    }

    int selectedDeviceId() {
        synchronized (lock) {
            return selectedOutputDevice != null ? selectedOutputDevice.getId() : AUTO_DEVICE_ID;
        }
    }

    String selectedDeviceName() {
        synchronized (lock) {
            return selectedOutputDevice != null ? deviceDisplayName(selectedOutputDevice) : "";
        }
    }

    /** Short label for the Now Playing bottom-bar Output button. */
    String outputButtonLabel() {
        synchronized (lock) {
            if (active && currentUsbDevice != null) {
                return "直通·" + compactDeviceName(deviceDisplayName(currentUsbDevice));
            }
            if (selectedOutputDevice != null) {
                return compactDeviceName(deviceDisplayName(selectedOutputDevice));
            }
            return "输出";
        }
    }

    /** Selects a specific local audio output by {@link AudioDeviceInfo#getId()}, or {@link #AUTO_DEVICE_ID}. */
    void selectOutputDevice(int deviceId) {
        synchronized (lock) {
            preferredDeviceId = deviceId > 0 ? deviceId : AUTO_DEVICE_ID;
            refreshUsbDeviceLocked();
            if (selectedOutputDevice != null && !isUsbOutput(selectedOutputDevice)) {
                clearAppliedMixerLocked();
                fallbackReason = "";
            } else if (enabled && lastRequestedSampleRate > 0) {
                clearAppliedMixerLocked();
                negotiateLocked(lastRequestedSampleRate, lastRequestedBitDepth, lastRequestedFloat, lastRequestedChannels);
            }
        }
        notifyTopologyChanged();
    }

    /** Enumerates user-selectable media audio outputs connected to this Android device. */
    List<OutputDeviceOption> listOutputDevices() {
        List<OutputDeviceOption> out = new ArrayList<>();
        if (audioManager == null) return out;
        AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (outputs == null) return out;
        for (AudioDeviceInfo dev : outputs) {
            if (dev == null || !dev.isSink()) continue;
            int type = dev.getType();
            if (!isSelectableMediaOutput(type)) continue;
            boolean usb = isUsbOutput(dev);
            boolean bp = false;
            String rates = "";
            if (Build.VERSION.SDK_INT >= 34 && usb) {
                List<Integer> bpRates = queryApi34BitPerfectRates(dev);
                bp = !bpRates.isEmpty();
                rates = formatRatesList(bpRates);
            }
            if (rates.isEmpty()) {
                rates = formatRatesArray(dev.getSampleRates());
            }
            out.add(new OutputDeviceOption(
                    dev.getId(),
                    type,
                    deviceDisplayName(dev),
                    deviceTypeLabel(type),
                    usb,
                    bp,
                    rates,
                    dev
            ));
        }
        Collections.sort(out, (a, b) -> {
            int cmp = Integer.compare(outputSortOrder(a.type), outputSortOrder(b.type));
            if (cmp != 0) return cmp;
            return a.name.compareToIgnoreCase(b.name);
        });
        return out;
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
        notifyTopologyChanged();
    }

    /**
     * Called synchronously inside {@link androidx.media3.exoplayer.audio.ForwardingAudioSink#configure}
     * right BEFORE ExoPlayer constructs the {@link android.media.AudioTrack}.
     *
     * <p>Negotiating {@code MIXER_BEHAVIOR_BIT_PERFECT} here ensures the very first AudioTrack created
     * for each track / sample-rate switch opens directly in Bit-Perfect mode without SRC, and returns
     * the lossless packing encoding (if any) needed by {@link BitPackingAudioProcessor}.
     */
    int prepareForFormat(Format inputFormat) {
        if (inputFormat == null) return C.ENCODING_INVALID;
        int sampleRate = inputFormat.sampleRate;
        int channels = inputFormat.channelCount > 0 ? inputFormat.channelCount : 2;
        int bitDepth = bitDepthFromExoEncoding(inputFormat.pcmEncoding);
        boolean isFloat = inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT;
        if (sampleRate <= 0) return C.ENCODING_INVALID;

        boolean changedState;
        int packingTarget;
        synchronized (lock) {
            boolean prevActive = active;
            boolean prevPending = pendingBitPerfect;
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
            packingTarget = (pendingBitPerfect || active)
                    ? resolvePackingTarget(inputFormat.pcmEncoding, negotiatedAndroidEncoding)
                    : C.ENCODING_INVALID;
            changedState = (prevActive != active)
                    || (prevPending != pendingBitPerfect)
                    || (prevRate != activeSampleRate)
                    || (prevDepth != activeBitDepth)
                    || !prevReason.equals(fallbackReason);
        }
        if (changedState) notifyFormatNegotiated();
        return packingTarget;
    }

    /**
     * Verifies the actual {@link AudioSink.AudioTrackConfig} created by ExoPlayer before reporting
     * {@code active = true}, eliminating "false Bit-Perfect" when AudioFlinger silently falls back.
     */
    void onAudioTrackInitialized(AudioSink.AudioTrackConfig config) {
        if (config == null) return;
        boolean changedState;
        synchronized (lock) {
            boolean prevActive = active;
            int prevRate = activeSampleRate;
            int prevDepth = activeBitDepth;
            String prevReason = fallbackReason;

            if (pendingBitPerfect && negotiatedSampleRate > 0) {
                if (verifyTrackMatchesNegotiated(config.sampleRate, config.encoding,
                        negotiatedSampleRate, negotiatedAndroidEncoding)) {
                    active = true;
                    activeSampleRate = negotiatedSampleRate;
                    activeBitDepth = negotiatedBitDepth;
                    activeEncodingLabel = androidEncodingLabel(negotiatedAndroidEncoding);
                    fallbackReason = "";
                } else {
                    active = false;
                    pendingBitPerfect = false;
                    activeSampleRate = 0;
                    activeBitDepth = 0;
                    activeEncodingLabel = "";
                    fallbackReason = String.format(Locale.ROOT,
                            "系统 AudioTrack 实际以 %s / %s 打开（期望 %s / %s），未进入 Bit-Perfect 直通，已回退系统音轨。",
                            formatRate(config.sampleRate), exoEncodingLabel(config.encoding),
                            formatRate(negotiatedSampleRate), androidEncodingLabel(negotiatedAndroidEncoding));
                }
            } else if (!enabled) {
                active = false;
            }
            changedState = (prevActive != active)
                    || (prevRate != activeSampleRate)
                    || (prevDepth != activeBitDepth)
                    || !prevReason.equals(fallbackReason);
        }
        if (changedState) notifyFormatNegotiated();
    }

    void onAudioTrackReleased() {
        boolean changedState;
        synchronized (lock) {
            changedState = active || pendingBitPerfect;
            active = false;
            pendingBitPerfect = false;
            activeSampleRate = 0;
            activeBitDepth = 0;
            activeEncodingLabel = "";
        }
        if (changedState) notifyFormatNegotiated();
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
            } else {
                active = false;
                pendingBitPerfect = false;
            }
        }
        notifyFormatNegotiated();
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
            selectedOutputDevice = null;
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
                headline = "需 Android 14+ 原生直通";
                detail = "当前为 Android " + Build.VERSION.RELEASE + "，系统未提供原生 USB Bit-Perfect API；常规音轨与 PEQ 仍可正常使用。";
            } else if (selectedOutputDevice != null && !isUsbOutput(selectedOutputDevice)) {
                headline = "已手动指定非 USB 输出";
                detail = "当前已手动选择「" + deviceDisplayName(selectedOutputDevice) + "」输出（PEQ 正常生效）；切回 USB DAC 或自动路由后恢复源码直通。";
            } else if (!usb) {
                headline = "等待接入 USB DAC";
                detail = "当前使用非 USB 输出（PEQ 正常生效）；插入支持 Bit-Perfect 的 USB DAC/小尾巴 后将自动锁定原采样率并旁路 DSP。";
            } else if (!dacSupportsBitPerfect) {
                headline = "设备未开放直通接口";
                detail = "已连接 " + devName + "，但当前系统/DAC 未上报 Bit-Perfect Mixer 属性；使用常规音轨输出（PEQ 可正常生效）。";
            } else if (active && activeSampleRate > 0) {
                headline = "Bit-Perfect 源码直通";
                String fmt = formatRate(activeSampleRate)
                        + (activeBitDepth > 0 ? " / " + activeBitDepth + "-bit" : "")
                        + (activeEncodingLabel.isEmpty() ? "" : " (" + activeEncodingLabel + ")");
                detail = "已校验绕过 Android SRC · " + fmt + " → " + devName + "（PEQ/ReplayGain 已自动旁路）";
            } else if (!fallbackReason.isEmpty()) {
                headline = "已回退系统音轨";
                detail = fallbackReason;
            } else {
                headline = "USB DAC 直通就绪";
                detail = "已锁定 " + devName
                        + (supportedRatesSummary.isEmpty() ? "" : "（支持 " + supportedRatesSummary + "）")
                        + "，开始播放后按曲目原采样率自动校验切换。";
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
        notifyTopologyChanged();
    }

    private void refreshUsbDeviceLocked() {
        if (audioManager == null) {
            currentUsbDevice = null;
            selectedOutputDevice = null;
            dacSupportsBitPerfect = false;
            supportedRatesSummary = "";
            return;
        }
        AudioDeviceInfo foundUsb = null;
        AudioDeviceInfo foundSelected = null;
        AudioDeviceInfo[] outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (outputs != null) {
            for (AudioDeviceInfo dev : outputs) {
                if (dev == null || !dev.isSink()) continue;
                if (preferredDeviceId != AUTO_DEVICE_ID && dev.getId() == preferredDeviceId) {
                    foundSelected = dev;
                }
                if (isUsbOutput(dev)) {
                    if (foundUsb == null || dev.getType() == AudioDeviceInfo.TYPE_USB_DEVICE) {
                        foundUsb = dev;
                    }
                }
            }
        }
        selectedOutputDevice = foundSelected;
        if (preferredDeviceId != AUTO_DEVICE_ID && foundSelected == null) {
            // Previously pinned device was unplugged: gracefully return to Auto.
            preferredDeviceId = AUTO_DEVICE_ID;
        }
        // If user explicitly pinned a specific USB DAC, negotiate Bit-Perfect against that exact device.
        if (foundSelected != null && isUsbOutput(foundSelected)) {
            foundUsb = foundSelected;
        }
        currentUsbDevice = foundUsb;
        if (foundUsb == null) {
            dacSupportsBitPerfect = false;
            supportedRatesSummary = "";
            return;
        }
        if (Build.VERSION.SDK_INT >= 34) {
            inspectApi34CapabilitiesLocked(foundUsb);
        } else {
            dacSupportsBitPerfect = false;
            supportedRatesSummary = formatRatesArray(foundUsb.getSampleRates());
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
        if (selectedOutputDevice != null && !isUsbOutput(selectedOutputDevice)) {
            clearAppliedMixerLocked();
            fallbackReason = "";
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
        pendingBitPerfect = false;
        negotiatedSampleRate = 0;
        negotiatedBitDepth = 0;
        negotiatedAndroidEncoding = 0;
        activeSampleRate = 0;
        activeBitDepth = 0;
        activeEncodingLabel = "";
    }

    private void notifyTopologyChanged() {
        revision.incrementAndGet();
        if (listener != null) {
            listener.onTopologyOrToggleChanged();
        }
    }

    private void notifyFormatNegotiated() {
        revision.incrementAndGet();
        if (listener != null) {
            listener.onFormatNegotiated();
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
    private List<Integer> queryApi34BitPerfectRates(AudioDeviceInfo device) {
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
            List<Integer> sorted = new ArrayList<>(bpRates);
            Collections.sort(sorted);
            return sorted;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    @RequiresApi(34)
    private void inspectApi34CapabilitiesLocked(AudioDeviceInfo device) {
        List<Integer> sorted = queryApi34BitPerfectRates(device);
        dacSupportsBitPerfect = !sorted.isEmpty();
        supportedRatesSummary = dacSupportsBitPerfect
                ? formatRatesList(sorted)
                : formatRatesArray(device.getSampleRates());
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
                // Wait for onAudioTrackInitialized to verify actual AudioTrackConfig before claiming active = true!
                pendingBitPerfect = true;
                active = false;
                negotiatedSampleRate = chosen.sampleRate;
                negotiatedBitDepth = chosen.bitDepth;
                negotiatedAndroidEncoding = chosen.androidEncoding;
                activeSampleRate = 0;
                activeBitDepth = 0;
                activeEncodingLabel = "";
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

    /** Returns the wider ExoPlayer PCM encoding for lossless zero-padding, or {@link C#ENCODING_INVALID}. */
    static int resolvePackingTarget(int inputExoEncoding, int negotiatedAndroidEncoding) {
        if (negotiatedAndroidEncoding == 21 && inputExoEncoding == C.ENCODING_PCM_16BIT) {
            return C.ENCODING_PCM_24BIT;
        }
        if (negotiatedAndroidEncoding == 22
                && (inputExoEncoding == C.ENCODING_PCM_16BIT || inputExoEncoding == C.ENCODING_PCM_24BIT)) {
            return C.ENCODING_PCM_32BIT;
        }
        return C.ENCODING_INVALID;
    }

    /** Verifies that the created AudioTrack's actual rate and encoding match the negotiated Bit-Perfect slot. */
    static boolean verifyTrackMatchesNegotiated(
            int actualSampleRate, int actualExoEncoding,
            int expectedSampleRate, int expectedAndroidEncoding) {
        if (expectedSampleRate <= 0 || actualSampleRate != expectedSampleRate) return false;
        switch (expectedAndroidEncoding) {
            case 2:  // ENCODING_PCM_16BIT
                return actualExoEncoding == C.ENCODING_PCM_16BIT;
            case 21: // ENCODING_PCM_24BIT_PACKED
                return actualExoEncoding == C.ENCODING_PCM_24BIT;
            case 22: // ENCODING_PCM_32BIT
                return actualExoEncoding == C.ENCODING_PCM_32BIT;
            case 4:  // ENCODING_PCM_FLOAT
                return actualExoEncoding == C.ENCODING_PCM_FLOAT;
            case 3:  // ENCODING_PCM_8BIT
                return actualExoEncoding == C.ENCODING_PCM_8BIT;
            default:
                return false;
        }
    }

    static String exoEncodingLabel(int exoEncoding) {
        switch (exoEncoding) {
            case C.ENCODING_PCM_16BIT: return "PCM 16-bit";
            case C.ENCODING_PCM_24BIT: return "PCM 24-bit";
            case C.ENCODING_PCM_32BIT: return "PCM 32-bit";
            case C.ENCODING_PCM_FLOAT: return "PCM Float";
            case C.ENCODING_PCM_8BIT: return "PCM 8-bit";
            default: return "PCM";
        }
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
            case AudioDeviceInfo.TYPE_LINE_ANALOG: return "模拟线性输出";
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return "数字同轴/光纤";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "内置扬声器";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "蓝牙 A2DP";
            case 26: return "LE Audio 蓝牙耳机"; // TYPE_BLE_HEADSET (API 31)
            case 27: return "LE Audio 蓝牙音箱"; // TYPE_BLE_SPEAKER (API 31)
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_HDMI_ARC: return "HDMI ARC";
            case 29: return "HDMI eARC"; // TYPE_HDMI_EARC (API 31)
            case AudioDeviceInfo.TYPE_DOCK: return "底座输出";
            case AudioDeviceInfo.TYPE_AUX_LINE: return "AUX 线性输出";
            default: return "音频输出 (" + type + ")";
        }
    }

    static boolean isSelectableMediaOutput(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_LINE_DIGITAL:
            case AudioDeviceInfo.TYPE_AUX_LINE:
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case 26: // TYPE_BLE_HEADSET
            case 27: // TYPE_BLE_SPEAKER
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case 29: // TYPE_HDMI_EARC
            case AudioDeviceInfo.TYPE_DOCK:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
                return true;
            default:
                return false;
        }
    }

    static int outputSortOrder(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_USB_DEVICE: return 0;
            case AudioDeviceInfo.TYPE_USB_HEADSET: return 1;
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return 2;
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return 3;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return 4;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return 5;
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_AUX_LINE: return 6;
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case 26:
            case 27: return 7;
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case 29: return 8;
            case AudioDeviceInfo.TYPE_DOCK: return 9;
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return 10;
            default: return 20;
        }
    }

    static String compactDeviceName(String name) {
        if (name == null) return "输出";
        String trimmed = name.trim();
        if (trimmed.isEmpty()) return "输出";
        return trimmed.length() > 10 ? trimmed.substring(0, 9) + "…" : trimmed;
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
