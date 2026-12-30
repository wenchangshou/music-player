package com.tidalgui.player;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** The destination captured by a download choice. It never follows a change of playback device. */
final class DownloadTarget {
    enum Kind { PHONE, SERVER, PLAYER }
    static final DownloadTarget PHONE = new DownloadTarget(Kind.PHONE, null, "本机");

    final Kind kind;
    final String key;
    final String label;

    private DownloadTarget(Kind kind, String key, String label) {
        this.kind = kind;
        this.key = key;
        this.label = label;
    }

    static DownloadTarget server(String origin, String account, String name) {
        return new DownloadTarget(Kind.SERVER, "server:" + origin + "/" + account, "云端 · " + name);
    }

    static DownloadTarget player(String id, String name) {
        return new DownloadTarget(Kind.PLAYER, id, "播放设备 · " + name);
    }

    static List<DownloadTarget> choices(DownloadTarget server, DownloadTarget player) {
        List<DownloadTarget> options = new ArrayList<>();
        options.add(PHONE);
        if (server != null) options.add(server);
        if (player != null) options.add(player);
        return options;
    }

    boolean matches(DownloadTarget current) {
        return current != null && kind == current.kind && Objects.equals(key, current.key);
    }

    /** The server's UI tokens for lossy tiers differ from the playback-device API tokens. */
    String quality(int index) {
        if (kind == Kind.SERVER) {
            if (index == 1) return "LOW";
            if (index == 2) return "LOW96";
        }
        return RemoteTidal.qualityName(index);
    }

    String quality(AlbumEditions.Edition edition) {
        if (kind == Kind.SERVER) {
            String token = AlbumEditions.remoteQualityToken(edition);
            if ("HIGH".equals(token)) return "LOW";
            if ("LOW".equals(token)) return "LOW96";
            return token;
        }
        return quality(AlbumEditions.downloadQualityFor(edition));
    }
}
