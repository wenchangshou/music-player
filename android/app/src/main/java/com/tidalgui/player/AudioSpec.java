package com.tidalgui.player;

import java.math.BigDecimal;
import java.util.Locale;
import org.json.JSONObject;

/** Source audio facts. File metadata describes the file; catalogue values never describe a live stream. */
final class AudioSpec {
    final String format;
    final String badge;
    final boolean highlighted;
    final int bitDepth;
    final int sampleRate;
    final int bitrate;

    private AudioSpec(String format, String quality, int depth, int rate, int bitrate) {
        this.format = format;
        boolean dsd = "DSD".equals(format);
        boolean lossy = isLossyCodec(format);
        // A lossy bitstream has no PCM word length. Any reported precision describes its decoder.
        bitDepth = dsd ? 1 : lossy ? 0 : Math.max(0, depth);
        sampleRate = dsd && rate < 1000000 ? 0 : Math.max(0, rate);
        this.bitrate = Math.max(0, bitrate);
        String tier = tierLabel(quality);
        boolean highResolution = (bitDepth > 16 || sampleRate > 48000)
                && (isLosslessCodec(format) || "WAV".equals(format) || "AIFF".equals(format)
                || "无损".equals(tier));
        if ("Hi-Res".equals(tier) && bitDepth > 0 && sampleRate > 0 && bitDepth <= 16 && sampleRate <= 48000) {
            tier = "";
        }
        highlighted = !lossy && (dsd || highResolution || "Hi-Res".equals(tier) || "超清母带".equals(tier));
        if (dsd) badge = dsdLabel(sampleRate);
        else if (lossy) badge = format;
        else if (highlighted && ("Hi-Res".equals(tier) || tier.isEmpty() || "无损".equals(tier))) {
            badge = format.isEmpty() ? "Hi-Res" : "Hi-Res " + format;
        } else if (tier.isEmpty() || ("无损".equals(tier) && isLosslessCodec(format))) {
            badge = format;
        } else badge = tier;
    }

    static AudioSpec catalogue(TidalClient.Track track) {
        if (track == null) return reported("", "", 0, 0, 0);
        JSONObject data = track.payload;
        boolean file = track.isLocal() || track.isSmb() || track.isWebdav();
        String format = formatName(data.optString("codec"));
        String mime = formatName(data.optString("mime", data.optString("mime_type")));
        String fileFormat = "";
        if (file) {
            String name = data.optString("file_name");
            int dot = name.lastIndexOf('.');
            if (dot >= 0) fileFormat = formatName(name.substring(dot + 1));
        }
        format = preferFormat(format, preferFormat(mime, fileFormat));
        String tier = file ? "" : data.optString("audioQuality");
        if (track.isNetease()) tier = data.optString("level", data.optString("maxLevel"));
        return new AudioSpec(format, tier, number(data, "bitDepth", "bit_depth"),
                number(data, "sampleRate", "sample_rate"), number(data, "bitrate", "bitRate"));
    }

    static AudioSpec playing(TidalClient.Track track, String codecOrMime, String actualQuality,
            int depth, int rate, int bitrate) {
        if (track == null || !(track.isLocal() || track.isSmb() || track.isWebdav())) {
            return reported(codecOrMime, actualQuality, depth, rate, bitrate);
        }
        AudioSpec file = catalogue(track);
        String codec = formatName(codecOrMime);
        String format = preferFormat(codec, file.format);
        // For native DSD the renderer may expose only its PCM conversion.
        if ("DSD".equals(file.format) && "PCM".equals(codec)) {
            return new AudioSpec("DSD", "", 1, file.sampleRate, file.bitrate);
        }
        return new AudioSpec(format, "", depth > 0 ? depth : file.bitDepth,
                rate > 0 ? rate : file.sampleRate, bitrate > 0 ? bitrate : file.bitrate);
    }

    static AudioSpec reported(String codecOrMime, String quality, int depth, int rate, int bitrate) {
        String format = formatName(codecOrMime);
        if (format.isEmpty()) format = formatName(quality);
        return new AudioSpec(format, quality, depth, rate, bitrate);
    }

    /** Prefer the active audio track's MIME, using declared codecs to resolve generic containers. */
    static String streamFormat(String sampleMimeType, String codecs, String providerFormat) {
        String declared = "";
        if (codecs != null && !codecs.isEmpty()) {
            for (String token : codecs.split(",")) {
                declared = formatName(token);
                if (!declared.isEmpty()) break;
            }
        }
        return preferFormat(formatName(sampleMimeType), preferFormat(declared, formatName(providerFormat)));
    }

    String resolution() {
        String depth = bitDepth > 0 ? bitDepth + " bit" : "";
        String rate = rateLabel();
        if (depth.isEmpty()) return rate;
        return rate.isEmpty() ? depth : depth + " / " + rate;
    }

    String rateLabel() {
        if (sampleRate <= 0) return "";
        boolean dsd = "DSD".equals(format);
        return BigDecimal.valueOf(sampleRate, dsd ? 6 : 3).stripTrailingZeros().toPlainString()
                + (dsd ? " MHz" : " kHz");
    }

    /** Facts printed beside the badge, excluding format names already present in it. */
    String detail() {
        String value = badge.contains(format) ? "" : format;
        value = join(value, resolution());
        return bitrate >= 1000 ? join(value, bitrate / 1000 + " kbps") : value;
    }

    String summary() {
        return join(badge, detail());
    }

    private static String join(String first, String second) {
        if (first.isEmpty()) return second;
        return second.isEmpty() ? first : first + " · " + second;
    }

    private static int number(JSONObject data, String key, String alias) {
        int value = data.optInt(key);
        return value > 0 ? value : Math.max(0, data.optInt(alias));
    }

    private static String preferFormat(String codec, String fallback) {
        if (codec.isEmpty()) return fallback;
        switch (codec) {
            case "PCM":
                if ("WAV".equals(fallback) || "AIFF".equals(fallback) || "DSD".equals(fallback)) return fallback;
                break;
            case "M4A":
                if ("AAC".equals(fallback) || "ALAC".equals(fallback)) return fallback;
                break;
            case "Ogg":
                if ("Opus".equals(fallback) || "Vorbis".equals(fallback)) return fallback;
                break;
            default: break;
        }
        return codec;
    }

    static boolean isLosslessCodec(String codecOrMime) {
        switch (formatName(codecOrMime)) {
            case "FLAC": case "PCM": case "APE": case "ALAC": case "DSD": return true;
            default: return false;
        }
    }

    private static boolean isLossyCodec(String format) {
        switch (format) {
            case "MP3": case "AAC": case "Opus": case "Vorbis": case "AC-3": case "E-AC-3":
            case "ADPCM": case "A-law": case "μ-law": return true;
            default: return false;
        }
    }

    private static String formatName(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        int parameter = value.indexOf(';');
        if (parameter >= 0) value = value.substring(0, parameter).trim();
        if (value.startsWith("audio/")) value = value.substring(6);
        if (value.startsWith("x-")) value = value.substring(2);
        if (value.startsWith("adpcm")) return "ADPCM";
        switch (value) {
            case "flac": return "FLAC";
            case "wav": case "wave": case "vnd.wave": return "WAV";
            case "alac": return "ALAC";
            case "ape": case "monkeys-audio": return "APE";
            case "raw": case "lpcm": case "pcm": return "PCM";
            case "aif": case "aiff": case "aifc": return "AIFF";
            case "wv": case "wavpack": return "WavPack";
            case "dsd": case "dsf": case "dff": return "DSD";
            case "aac": case "mp4a-latm": case "adts": case "mp4a.40.1": case "mp4a.40.2":
            case "mp4a.40.3": case "mp4a.40.4": case "mp4a.40.5": case "mp4a.40.17":
            case "mp4a.40.23": case "mp4a.40.29": case "mp4a.40.39": case "mp4a.40.42": return "AAC";
            case "mp3": case "mpeg": case "mp4a.6b": case "mp4a.40.34": return "MP3";
            case "opus": return "Opus";
            case "vorbis": return "Vorbis";
            case "ogg": case "oga": case "application/ogg": return "Ogg";
            case "m4a": case "mp4": return "M4A";
            case "wma": case "ms-wma": return "WMA";
            case "g711-alaw": case "alaw": return "A-law";
            case "g711-mlaw": case "mulaw": return "μ-law";
            case "ac3": case "ac-3": return "AC-3";
            case "eac3": case "e-ac-3": return "E-AC-3";
            default: return "";
        }
    }

    private static String tierLabel(String value) {
        if (value == null) return "";
        String tier = value.trim();
        if (tier.startsWith("网易云 · ")) tier = tier.substring("网易云 · ".length()).trim();
        for (int i = 0; i < NeteaseClient.PLAY_LEVELS.length; i++) {
            if (NeteaseClient.PLAY_LEVELS[i].equalsIgnoreCase(tier) || NeteaseClient.PLAY_NAMES[i].equals(tier)) {
                return NeteaseClient.PLAY_NAMES[i];
            }
        }
        switch (tier.toUpperCase(Locale.ROOT)) {
            case "HI_RES_LOSSLESS": case "HIRES_LOSSLESS": case "HI_RES": case "HI-RES": return "Hi-Res";
            case "MQA": return "MQA";
            case "HIGH": case "LOW": return "有损";
            default: return "";
        }
    }

    private static String dsdLabel(int rate) {
        for (int factor = 64; factor <= 1024; factor *= 2) {
            if (rate == 44100 * factor || rate == 48000 * factor) return "DSD" + factor;
        }
        return "DSD";
    }
}
