package com.tidalgui.player;


enum SearchSource {
    LOCAL("本地音乐"), TIDAL("TIDAL"), QOBUZ("Qobuz"), NETEASE("网易云");
    final String label;
    SearchSource(String label) { this.label = label; }

    String homeTitle() {
        switch (this) {
            case TIDAL: return "TIDAL";
            case QOBUZ: return "Qobuz";
            case NETEASE: return "网易云音乐";
            default: return "听音室";
        }
    }

    boolean includes(TidalClient.Track track) {
        switch (this) {
            case TIDAL: return track.needsTidal();
            case QOBUZ: return track.isQobuz();
            case NETEASE: return track.isNetease();
            default: return (track.isLocal() || track.isWebdav() || track.isSmb()) && !ClassicalMeta.isClassical(track);
        }
    }
}
