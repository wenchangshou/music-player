package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 纯本地模式：只播放本机的音乐，不发起任何网络请求。TIDAL、网易云、WebDAV、SMB 入口隐藏，
 * 不连播放器账号的服务器，不用 AI，未完成的下载暂停（关闭后继续）。局域网遥控默认也关，可单独打开。
 * 登录、下载记录和设置都保留，关闭后立刻恢复原样。只由用户手动开关，不随网络自动切换。
 */
final class PureLocal {
    static final String KEY = "pure_local";
    /** Keep LAN remote control running in pure local mode. */
    static final String LAN = "pure_local_lan";
    /** The one-time "no network, switch to pure local?" prompt has been shown. */
    static final String ASKED = "pure_local_asked";

    private static volatile Boolean on;

    private PureLocal() {}

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("tidal", Context.MODE_PRIVATE);
    }

    static boolean on(Context context) {
        Boolean value = on;
        if (value == null) on = value = prefs(context).getBoolean(KEY, false);
        return value;
    }

    /** For code without a context; false until a screen or the service has read the setting. */
    static boolean on() {
        Boolean value = on;
        return value != null && value;
    }

    static boolean lan(Context context) {
        return prefs(context).getBoolean(LAN, false);
    }

    static void set(Context context, boolean enabled) {
        on = enabled;
        prefs(context).edit().putBoolean(KEY, enabled).apply();
    }

    /** Whether this song can play in pure local mode: files on this device only. */
    static boolean playable(TidalClient.Track track) {
        return track != null && track.isLocal();
    }
}
