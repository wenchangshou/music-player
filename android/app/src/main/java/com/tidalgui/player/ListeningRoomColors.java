package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

final class ListeningRoomColors {
    static final String PREFS = "listening_room_theme";
    static final String KEY_LIGHT = "light_theme";
    static final String KEY_MODE = "theme_mode";

    static final int MODE_DARK = 0;
    static final int MODE_LIGHT = 1;
    static final int MODE_SYSTEM = 2;

    static int BG;
    static int SURFACE;
    static int RAISED;
    static int INK;
    static int MUTED;
    static int ACCENT;
    static int GOLD;
    static int SELECTED_SURFACE;
    static int BORDER;

    static int DANGER;
    static int PRESS_TINT;
    static int CHIP_BG;
    static int CHIP_TEXT;
    static int CHIP_ICON;
    static int TRACK_BG;
    static int HANDLE;
    static int ACCENT_TINT;
    static int ACCENT_TINT_STRONG;
    static int ACCENT_BORDER;
    static int HERO_SCRIM_TOP;
    static int HERO_SCRIM_MID;
    static int LYRIC_ACTIVE;
    static int LYRIC_INACTIVE;
    static int LYRIC_TRANS_ACTIVE;
    static int LYRIC_TRANS_INACTIVE;
    static int SPECTRUM_PEAK;
    static int SPECTRUM_TOP;
    static int SPECTRUM_BOTTOM;
    static int ON_ACCENT;
    static int CONTROL_SURFACE;
    static int STAGE_TOP;
    static int SPEC_CARD_BG;

    private static boolean light;
    private static int currentMode = MODE_DARK;

    static {
        apply(false);
    }

    static boolean isLight() {
        return light;
    }

    static int currentMode() {
        return currentMode;
    }

    static int mode(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (prefs.contains(KEY_MODE)) {
            int m = prefs.getInt(KEY_MODE, MODE_DARK);
            if (m == MODE_DARK || m == MODE_LIGHT || m == MODE_SYSTEM) return m;
        }
        return prefs.getBoolean(KEY_LIGHT, false) ? MODE_LIGHT : MODE_DARK;
    }

    static boolean resolveIsLight(int themeMode, int uiMode) {
        if (themeMode == MODE_LIGHT) return true;
        if (themeMode == MODE_DARK) return false;
        return (uiMode & Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES;
    }

    static boolean load(Context context) {
        int themeMode = mode(context);
        currentMode = themeMode;
        int uiMode = context.getResources().getConfiguration().uiMode;
        boolean isLight = resolveIsLight(themeMode, uiMode);
        apply(isLight);
        return isLight;
    }

    static void save(Context context, boolean isLight) {
        saveMode(context, isLight ? MODE_LIGHT : MODE_DARK);
    }

    static void saveMode(Context context, int themeMode) {
        int clamped = (themeMode == MODE_LIGHT || themeMode == MODE_SYSTEM) ? themeMode : MODE_DARK;
        currentMode = clamped;
        int uiMode = context.getResources().getConfiguration().uiMode;
        boolean resolvedLight = resolveIsLight(clamped, uiMode);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_MODE, clamped)
                .putBoolean(KEY_LIGHT, resolvedLight)
                .apply();
        apply(resolvedLight);
    }

    static void apply(boolean isLight) {
        light = isLight;
        if (isLight) {
            BG = 0xfff6f7f9;               // 陶瓷微冷白
            SURFACE = 0xffffffff;          // 纯净卡片白
            RAISED = 0xfff0f2f5;           // 轻柔雾灰面
            INK = 0xff14181f;              // 锐利炭墨
            MUTED = 0xff66707f;            // 沉稳石板灰
            ACCENT = 0xffb87d20;           // 温润拉丝香槟金
            GOLD = ACCENT;
            SELECTED_SURFACE = 0xfffbf4e6; // 轻透香槟选中底
            BORDER = 0x140f172a;           // 1px 精致微边框

            DANGER = 0xffc93b3b;
            PRESS_TINT = 0x160f172a;
            CHIP_BG = 0x0b0f172a;
            CHIP_TEXT = 0xcc14181f;
            CHIP_ICON = 0x9914181f;
            TRACK_BG = 0x1c0f172a;
            HANDLE = 0x260f172a;
            ACCENT_TINT = 0x14b87d20;
            ACCENT_TINT_STRONG = 0x24b87d20;
            ACCENT_BORDER = 0x48b87d20;
            HERO_SCRIM_TOP = 0x44f6f7f9;
            HERO_SCRIM_MID = 0xd8ffffff;
            LYRIC_ACTIVE = 0xff14181f;
            LYRIC_INACTIVE = 0x7014181f;
            LYRIC_TRANS_ACTIVE = 0xc414181f;
            LYRIC_TRANS_INACTIVE = 0x6214181f;
            SPECTRUM_PEAK = 0xff8a5a12;
            SPECTRUM_TOP = 0xffdfa94b;
            SPECTRUM_BOTTOM = 0xff8a5a12;
            ON_ACCENT = 0xffffffff;
            CONTROL_SURFACE = 0xffffffff;
            STAGE_TOP = 0xfff6f7f9;
            SPEC_CARD_BG = 0xffffffff;
        } else {
            BG = 0xff090c10;               // 深邃曜石黑
            SURFACE = 0xff12171f;          // 哑光暗岩灰
            RAISED = 0xff181f2a;           // 微高亮表面
            INK = 0xfff0f4f8;              // 纯净银白
            MUTED = 0xff8b949e;            // 优雅辅助银灰
            ACCENT = 0xffd4a359;           // 发烧级哑光琥珀金 (Hi-Fi Amber Gold)
            GOLD = ACCENT;
            SELECTED_SURFACE = 0xff302921;
            BORDER = 0x1affffff;           // 1px 微边框半透白

            DANGER = 0xffff8f8f;
            PRESS_TINT = 0x2effffff;
            CHIP_BG = 0x18ffffff;
            CHIP_TEXT = 0xccffffff;
            CHIP_ICON = 0x99ffffff;
            TRACK_BG = 0x33ffffff;
            HANDLE = 0x33ffffff;
            ACCENT_TINT = 0x22d4a359;
            ACCENT_TINT_STRONG = 0x33d4a359;
            ACCENT_BORDER = 0x66d4a359;
            HERO_SCRIM_TOP = 0x66090c10;
            HERO_SCRIM_MID = 0xda12171f;
            LYRIC_ACTIVE = 0xffffffff;
            LYRIC_INACTIVE = 0x55ffffff;
            LYRIC_TRANS_ACTIVE = 0xd0ffffff;
            LYRIC_TRANS_INACTIVE = 0x66ffffff;
            SPECTRUM_PEAK = 0xfff3e2c2;
            SPECTRUM_TOP = 0xfff6e7c8;
            SPECTRUM_BOTTOM = 0xff8c6230;
            ON_ACCENT = 0xff1a1206;
            CONTROL_SURFACE = RAISED;
            STAGE_TOP = SURFACE;
            SPEC_CARD_BG = CHIP_BG;
        }
    }

    private ListeningRoomColors() {}
}
