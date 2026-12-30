package com.tidalgui.player;

import org.json.JSONObject;

import java.util.Arrays;

/** One revision of the cloud listener's recommendations. Draft edits never modify the live snapshot. */
final class RecommendationTuning {
    static final String[] TASTES = {"balanced", "recent", "longTerm"};
    static final String[] FATIGUES = {"balanced", "gentle", "strong", "off"};
    static final String[] GROUPS = {"familiar", "rediscover", "explore"};
    final long version, pauseUntil;
    final int taste, fatigue;
    final boolean smartSupported, smartMix;
    private final int[] shares;

    private RecommendationTuning(int[] shares, int taste, int fatigue, long pauseUntil, long version,
                                 boolean smartSupported, boolean smartMix) {
        this.shares = shares;
        this.taste = taste;
        this.fatigue = fatigue;
        this.pauseUntil = pauseUntil;
        this.version = version;
        this.smartSupported = smartSupported;
        this.smartMix = smartSupported && smartMix;
    }

    /** An older or partially upgraded server must not invite an edit using invented defaults. */
    static RecommendationTuning from(JSONObject envelope) {
        JSONObject data = envelope.optJSONObject("tuning");
        if (data == null) return null;
        int[] shares = new int[GROUPS.length];
        int sum = 0;
        for (int i = 0; i < shares.length; i++) {
            long value = integer(data, GROUPS[i]);
            if (value < 0 || value > 100) return null;
            shares[i] = (int) value;
            sum += shares[i];
        }
        long version = integer(data, "version");
        long until = integer(data, "pauseUntil");
        int taste = Arrays.asList(TASTES).indexOf(data.optString("taste"));
        int fatigue = Arrays.asList(FATIGUES).indexOf(data.optString("fatigue"));
        if (sum != 100 || taste < 0 || fatigue < 0 || version < 0 || until < 0) return null;
        return new RecommendationTuning(shares, taste, fatigue, until, version,
                data.opt("smartMix") instanceof Boolean, data.optBoolean("smartMix"));
    }

    private static long integer(JSONObject data, String name) {
        Object value = data.opt(name);
        return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : -1;
    }

    boolean paused(long nowSeconds) { return pauseUntil > nowSeconds; }
    int share(int index) { return shares[index]; }

    RecommendationTuning defaults() {
        return new RecommendationTuning(new int[]{60, 20, 20}, 0, 0, pauseUntil, version, smartSupported, false);
    }

    RecommendationTuning smart(boolean enabled) {
        return new RecommendationTuning(shares, taste, fatigue, pauseUntil, version, smartSupported, enabled);
    }

    /** Only use an effective mix when the server supplies a complete, valid allocation. */
    RecommendationTuning effective(JSONObject envelope) {
        JSONObject mix = envelope.optJSONObject("effectiveMix");
        if (!smartMix || mix == null || !mix.optBoolean("adaptive")) return this;
        int[] values = new int[GROUPS.length];
        for (int i = 0; i < GROUPS.length; i++) {
            long value = integer(mix, GROUPS[i]);
            if (value < 0 || value > 100 || share(i) == 0 && value != 0) return this;
            values[i] = (int) value;
        }
        RecommendationTuning adjusted = exact(values);
        return adjusted != null ? adjusted : this;
    }

    RecommendationTuning choices(int taste, int fatigue) {
        return new RecommendationTuning(shares, taste, fatigue, pauseUntil, version, smartSupported, smartMix);
    }

    /** Keep the other two shares proportional, or split evenly when moving down from 100%. */
    RecommendationTuning adjust(int index, int percent) {
        if (percent < 0 || percent > 100) throw new IllegalArgumentException("百分比超出范围");
        int left = 100 - percent, previous = 100 - shares[index];
        int a = index == 0 ? 1 : 0;
        int b = index == 2 ? 1 : 2;
        int[] next = shares.clone();
        next[index] = percent;
        next[a] = previous == 0 ? (left + 1) / 2 : (left * shares[a] + previous / 2) / previous;
        next[b] = left - next[a];
        return new RecommendationTuning(next, taste, fatigue, pauseUntil, version, smartSupported, smartMix);
    }

    RecommendationTuning exact(int[] values) {
        if (values.length != shares.length) return null;
        int total = 0;
        for (int value : values) {
            if (value < 0 || value > 100) return null;
            total += value;
        }
        return total == 100 ? new RecommendationTuning(values.clone(), taste, fatigue, pauseUntil, version, smartSupported, smartMix) : null;
    }

    boolean sameSettings(RecommendationTuning other) {
        return other.taste == taste && other.fatigue == fatigue && smartMix == other.smartMix
                && Arrays.equals(other.shares, shares);
    }

    /** CloudPersonal.request adds expectedUsername after pinning the active account token. */
    JSONObject request(Boolean pauseLearning) throws Exception {
        JSONObject message = new JSONObject().put("op", "library").put("action", "personal-tuning")
                .put("expectedVersion", version);
        if (pauseLearning != null) return message.put("pauseLearning", pauseLearning.booleanValue());
        JSONObject tuning = new JSONObject().put("taste", TASTES[taste]).put("fatigue", FATIGUES[fatigue]);
        for (int i = 0; i < shares.length; i++) tuning.put(GROUPS[i], shares[i]);
        if (smartSupported) tuning.put("smartMix", smartMix);
        return message.put("tuning", tuning);
    }
}
