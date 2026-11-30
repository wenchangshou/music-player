package com.tidalgui.player;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the listening guide can stand on besides the model's memory: where this recording actually
 * gets louder or quieter (measured from the decoded audio of a local file), and where the voice
 * comes in, pauses and repeats (from the song's synced lyrics). The guide's sections must start at
 * these measured times, so they follow the recording instead of a guess about a typical one.
 */
final class GuideEvidence {
    /** Text for the prompt; empty when nothing was measured. */
    final String facts;
    /** Measured times in seconds a section may start at. */
    final List<Long> anchors;
    /** What the times come from, for the guide's header. */
    final String basis;

    GuideEvidence(String facts, List<Long> anchors, String basis) {
        this.facts = facts == null ? "" : facts;
        this.anchors = anchors == null ? Collections.emptyList() : anchors;
        this.basis = basis == null ? "" : basis;
    }

    static final GuideEvidence NONE = new GuideEvidence("", null, "");

    boolean isEmpty() {
        return anchors.isEmpty();
    }

    /** Loudness and lyric timing combined; either may be missing. */
    static GuideEvidence of(float[] loudness, String subtitles) {
        StringBuilder facts = new StringBuilder();
        TreeSet<Long> anchors = new TreeSet<>();
        List<String> basis = new ArrayList<>();
        if (loudness != null && loudness.length >= 20) {
            List<long[]> sections = sections(loudness);
            if (sections.size() >= 2) {
                facts.append(describeLoudness(sections, loudness));
                for (long[] section : sections) anchors.add(section[0]);
                basis.add("响度变化");
            }
        }
        String vocals = vocalTimeline(subtitles, anchors);
        if (!vocals.isEmpty()) {
            if (facts.length() > 0) facts.append('\n');
            facts.append(vocals);
            basis.add("歌词时间轴");
        }
        if (anchors.size() < 2) return NONE;
        return new GuideEvidence(facts.toString(), new ArrayList<>(anchors), String.join("与", basis));
    }

    // --- Loudness --------------------------------------------------------------------------------

    private static final long BUDGET_MS = 25_000;
    private static final int MAX_SECONDS = 25 * 60;

    /**
     * Loudness of each second in dB (full scale), or null when the file cannot be decoded in time.
     * Decodes on the calling thread; only every other frame is measured, which is plenty for loudness.
     */
    static float[] measure(Context context, Uri uri) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        long deadline = System.currentTimeMillis() + BUDGET_MS;
        try {
            extractor.setDataSource(context, uri, null);
            MediaFormat input = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    input = format;
                    break;
                }
            }
            if (input == null) return null;
            codec = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME));
            codec.configure(input, null, null, 0);
            codec.start();
            int rate = input.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? input.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = input.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? input.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            boolean floats = false;
            List<Float> seconds = new ArrayList<>();
            double sum = 0;
            long counted = 0, frames = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            while (System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(5000);
                    if (in >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(in);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 5000);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat format = codec.getOutputFormat();
                    if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    // "pcm-encoding" (API 24): 4 is float; older devices always give 16-bit.
                    floats = format.containsKey("pcm-encoding") && format.getInteger("pcm-encoding") == 4;
                    continue;
                }
                if (out < 0) continue;
                ByteBuffer pcm = codec.getOutputBuffer(out);
                if (pcm != null && info.size > 0) {
                    pcm.position(info.offset).limit(info.offset + info.size);
                    pcm = pcm.slice().order(ByteOrder.nativeOrder());
                    int width = floats ? 4 : 2;
                    int frameBytes = width * Math.max(1, channels);
                    int count = info.size / frameBytes;
                    for (int f = 0; f < count; f++, frames++) {
                        if ((f & 1) == 0) {
                            int at = f * frameBytes;
                            float value = floats ? pcm.getFloat(at) : pcm.getShort(at) / 32768f;
                            sum += value * value;
                            counted++;
                        }
                        if (frames > 0 && frames % rate == 0) {
                            seconds.add(decibels(sum, counted));
                            sum = 0;
                            counted = 0;
                            if (seconds.size() >= MAX_SECONDS) return toArray(seconds);
                        }
                    }
                }
                codec.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    if (counted > rate / 4) seconds.add(decibels(sum, counted));
                    return toArray(seconds);
                }
            }
            return null; // Too slow: better no measurement than half of one.
        } catch (IOException | RuntimeException unsupported) {
            return null;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                }
                codec.release();
            }
            extractor.release();
        }
    }

    private static float decibels(double sum, long count) {
        double rms = count == 0 ? 0 : Math.sqrt(sum / count);
        return (float) Math.max(-90, 20 * Math.log10(Math.max(rms, 1e-5)));
    }

    private static float[] toArray(List<Float> values) {
        float[] out = new float[values.size()];
        for (int i = 0; i < out.length; i++) out[i] = values.get(i);
        return out;
    }

    private static final int WINDOW = 6;
    private static final float STEP_DB = 3f;
    private static final int MIN_GAP = 10;
    private static final int MAX_SECTIONS = 12;

    /**
     * Sections where the level clearly changes: {start second, end second, mean dB}. A boundary is
     * where the six seconds after differ from the six before by 3 dB or more, at least 10 s apart.
     */
    static List<long[]> sections(float[] db) {
        int n = db.length;
        float[] smooth = new float[n];
        for (int i = 0; i < n; i++) {
            float total = 0;
            int count = 0;
            for (int j = Math.max(0, i - 1); j <= Math.min(n - 1, i + 1); j++, count++) total += db[j];
            smooth[i] = total / count;
        }
        List<int[]> candidates = new ArrayList<>();
        float[] step = new float[n];
        for (int t = WINDOW; t <= n - WINDOW; t++) {
            step[t] = mean(smooth, t, t + WINDOW) - mean(smooth, t - WINDOW, t);
        }
        for (int t = WINDOW; t <= n - WINDOW; t++) {
            float size = Math.abs(step[t]);
            if (size < STEP_DB) continue;
            boolean peak = true;
            for (int j = Math.max(WINDOW, t - 4); j <= Math.min(n - WINDOW, t + 4) && peak; j++) {
                if (Math.abs(step[j]) > size || (Math.abs(step[j]) == size && j < t)) peak = false;
            }
            if (peak) candidates.add(new int[] {t, Math.round(size * 100)});
        }
        Collections.sort(candidates, (a, b) -> Integer.compare(b[1], a[1]));
        TreeSet<Integer> chosen = new TreeSet<>();
        for (int[] candidate : candidates) {
            if (chosen.size() >= MAX_SECTIONS - 1) break;
            Integer lower = chosen.floor(candidate[0]), higher = chosen.ceiling(candidate[0]);
            if (candidate[0] < MIN_GAP || n - candidate[0] < MIN_GAP / 2) continue;
            if ((lower != null && candidate[0] - lower < MIN_GAP) || (higher != null && higher - candidate[0] < MIN_GAP)) continue;
            chosen.add(candidate[0]);
        }
        List<long[]> sections = new ArrayList<>();
        int start = 0;
        for (int boundary : chosen) {
            sections.add(new long[] {start, boundary, Math.round(mean(db, start, boundary))});
            start = boundary;
        }
        sections.add(new long[] {start, n, Math.round(mean(db, start, n))});
        return sections;
    }

    private static float mean(float[] values, int from, int to) {
        float total = 0;
        for (int i = from; i < to; i++) total += values[i];
        return to > from ? total / (to - from) : -90;
    }

    static String describeLoudness(List<long[]> sections, float[] db) {
        long loudest = Long.MIN_VALUE;
        for (long[] section : sections) loudest = Math.max(loudest, section[2]);
        int peak = 0;
        for (int i = 1; i < db.length; i++) if (db[i] > db[peak]) peak = i;
        StringBuilder text = new StringBuilder("本录音实测的响度分段（dB 相对全曲最响的一段；0 最响，越负越轻）：\n");
        for (long[] section : sections) {
            long relative = section[2] - loudest;
            String feel = section[2] < -50 ? "几乎无声" : relative >= -2 ? "最强" : relative >= -6 ? "较强"
                    : relative >= -12 ? "中等" : "轻柔";
            text.append("· ").append(ListeningGuide.clock(section[0])).append("–").append(ListeningGuide.clock(section[1]))
                    .append(String.format(Locale.ROOT, "  %+d dB  ", relative)).append(feel).append('\n');
        }
        text.append("全曲最响的一秒约在 ").append(ListeningGuide.clock(peak)).append('\n');
        return text.toString();
    }

    // --- Lyric timing ----------------------------------------------------------------------------

    private static final Pattern STAMP = Pattern.compile("\\[(\\d{1,4}):(\\d{2})(?:[.:]\\d{1,3})?[^\\]\\[]{0,6}]");
    private static final int GAP = 8;

    /**
     * Where the voice enters, pauses (likely intro, interlude or outro) and repeats an earlier
     * passage (likely the chorus), from synced lyrics. Only times go to the model, not the words.
     * Adds those times to {@code anchors}; empty when the lyrics are too few or not synced.
     */
    static String vocalTimeline(String subtitles, java.util.Set<Long> anchors) {
        if (subtitles == null || subtitles.isEmpty()) return "";
        List<Long> times = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        for (String raw : subtitles.split("\\r?\\n")) {
            Matcher m = STAMP.matcher(raw.trim());
            int offset = 0;
            List<Long> at = new ArrayList<>();
            while (m.find() && m.start() == offset) {
                at.add(Long.parseLong(m.group(1)) * 60 + Long.parseLong(m.group(2)));
                offset = m.end();
            }
            String text = raw.trim().substring(offset).trim();
            if (at.isEmpty() || text.isEmpty() || text.matches("^[^:：]{1,12}[:：].*")) continue;
            for (long time : at) {
                times.add(time);
                lines.add(text);
            }
        }
        if (times.size() < 6) return "";
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < times.size(); i++) order.add(i);
        Collections.sort(order, (a, b) -> Long.compare(times.get(a), times.get(b)));
        Map<String, Integer> seen = new HashMap<>();
        for (String line : lines) {
            String key = line.replaceAll("[\\s\\p{Punct}，。！？、]", "").toLowerCase(Locale.ROOT);
            seen.merge(key, 1, Integer::sum);
        }
        StringBuilder text = new StringBuilder("本录音歌词时间轴（来自同步歌词，只列时间）：\n");
        long first = times.get(order.get(0));
        text.append("· 人声在 ").append(ListeningGuide.clock(first)).append(" 进入\n");
        if (first >= 5) anchors.add(0L);
        anchors.add(first);
        List<String> gaps = new ArrayList<>();
        List<String> repeats = new ArrayList<>();
        boolean previousRepeated = false;
        for (int k = 0; k < order.size(); k++) {
            int i = order.get(k);
            long time = times.get(i);
            if (k > 0) {
                long before = times.get(order.get(k - 1));
                if (time - before >= GAP + 4) {
                    // The last line still sings for a few seconds; the pause starts after it.
                    long pause = Math.min(time - 1, before + 4);
                    gaps.add(ListeningGuide.clock(pause) + "–" + ListeningGuide.clock(time));
                    anchors.add(pause);
                    anchors.add(time);
                    previousRepeated = false;
                }
            }
            String key = lines.get(i).replaceAll("[\\s\\p{Punct}，。！？、]", "").toLowerCase(Locale.ROOT);
            boolean repeated = seen.getOrDefault(key, 0) >= 2;
            if (repeated && !previousRepeated && repeats.size() < 6) {
                repeats.add(ListeningGuide.clock(time));
                anchors.add(time);
            }
            previousRepeated = repeated;
        }
        long last = times.get(order.get(order.size() - 1));
        if (!gaps.isEmpty()) text.append("· 人声停顿（多为间奏）：").append(String.join("、", gaps)).append('\n');
        if (!repeats.isEmpty()) text.append("· 重复出现的段落（多为副歌）开始于：").append(String.join("、", repeats)).append('\n');
        text.append("· 最后一句人声在 ").append(ListeningGuide.clock(last)).append('\n');
        anchors.add(last + 4);
        return text.toString();
    }

    /** The measured time nearest {@code at} when within 8 s, else {@code at}. */
    static long snap(long at, List<Long> anchors) {
        long best = at;
        long distance = 9;
        for (long anchor : anchors) {
            long d = Math.abs(anchor - at);
            if (d < distance) {
                distance = d;
                best = anchor;
            }
        }
        return best;
    }
}
