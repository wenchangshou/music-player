package com.tidalgui.player;

enum CloudMusicKind {
    STANDARD("标准音乐", StorageLocations.AUDIO),
    CLASSICAL("古典音乐", StorageLocations.CLASSICAL);

    final String label;
    final String storage;

    CloudMusicKind(String label, String storage) {
        this.label = label;
        this.storage = storage;
    }

    static CloudMusicKind of(TidalClient.Track t) {
        boolean classical = t.payload.has("classical")
                ? t.payload.optBoolean("classical") || t.payload.optInt("classical") == 1
                : ClassicalMeta.isClassical(t);
        return classical ? CLASSICAL : STANDARD;
    }
}
