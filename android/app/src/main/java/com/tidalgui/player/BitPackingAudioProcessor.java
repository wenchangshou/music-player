package com.tidalgui.player;

import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Lossless zero-padding PCM container packer placed immediately before {@code DefaultAudioSink}.
 *
 * <p>Many Android 14+ USB DACs expose only 24-bit packed or 32-bit integer Bit-Perfect slots
 * (e.g. {@code ENCODING_PCM_24BIT_PACKED} or {@code ENCODING_PCM_32BIT}) at 44.1 / 48 kHz.
 * Packing 16-bit PCM into 24-bit or 32-bit (or 24-bit into 32-bit) by zero-filling the least
 * significant byte(s) is mathematically bit-exact and allows {@code AudioTrack} to open directly
 * in {@code MIXER_BEHAVIOR_BIT_PERFECT} without AudioFlinger fallback or resampling.
 */
@UnstableApi
final class BitPackingAudioProcessor extends BaseAudioProcessor {

    private volatile int targetEncoding = C.ENCODING_INVALID;

    /**
     * Sets the desired wider integer PCM encoding ({@link C#ENCODING_PCM_24BIT},
     * {@link C#ENCODING_PCM_32BIT}), or {@link C#ENCODING_INVALID} for zero-overhead bypass.
     * Must be called before {@code DefaultAudioSink.configure(...)}.
     */
    void setTargetEncoding(int exoEncoding) {
        this.targetEncoding = exoEncoding;
    }

    int targetEncoding() {
        return targetEncoding;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat) throws UnhandledAudioFormatException {
        int dst = this.targetEncoding;
        int src = inputAudioFormat.encoding;
        if (inputAudioFormat.channelCount <= 0 || inputAudioFormat.sampleRate <= 0) {
            return AudioFormat.NOT_SET;
        }
        if (dst == C.ENCODING_PCM_24BIT && src == C.ENCODING_PCM_16BIT) {
            return new AudioFormat(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, C.ENCODING_PCM_24BIT);
        }
        if (dst == C.ENCODING_PCM_32BIT && (src == C.ENCODING_PCM_16BIT || src == C.ENCODING_PCM_24BIT)) {
            return new AudioFormat(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, C.ENCODING_PCM_32BIT);
        }
        return AudioFormat.NOT_SET;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int remaining = inputBuffer.remaining();
        if (remaining == 0) return;

        int srcEnc = inputAudioFormat.encoding;
        int dstEnc = outputAudioFormat.encoding;
        inputBuffer.order(ByteOrder.LITTLE_ENDIAN);

        if (srcEnc == C.ENCODING_PCM_16BIT && dstEnc == C.ENCODING_PCM_24BIT) {
            int samples = remaining / 2;
            ByteBuffer out = replaceOutputBuffer(samples * 3).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < samples; i++) {
                byte lo = inputBuffer.get();
                byte hi = inputBuffer.get();
                out.put((byte) 0);
                out.put(lo);
                out.put(hi);
            }
            out.flip();
            return;
        }

        if (srcEnc == C.ENCODING_PCM_16BIT && dstEnc == C.ENCODING_PCM_32BIT) {
            int samples = remaining / 2;
            ByteBuffer out = replaceOutputBuffer(samples * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < samples; i++) {
                byte lo = inputBuffer.get();
                byte hi = inputBuffer.get();
                out.put((byte) 0);
                out.put((byte) 0);
                out.put(lo);
                out.put(hi);
            }
            out.flip();
            return;
        }

        if (srcEnc == C.ENCODING_PCM_24BIT && dstEnc == C.ENCODING_PCM_32BIT) {
            int samples = remaining / 3;
            ByteBuffer out = replaceOutputBuffer(samples * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < samples; i++) {
                byte b0 = inputBuffer.get();
                byte b1 = inputBuffer.get();
                byte b2 = inputBuffer.get();
                out.put((byte) 0);
                out.put(b0);
                out.put(b1);
                out.put(b2);
            }
            out.flip();
            return;
        }

        ByteBuffer out = replaceOutputBuffer(remaining);
        out.put(inputBuffer);
        out.flip();
    }
}
