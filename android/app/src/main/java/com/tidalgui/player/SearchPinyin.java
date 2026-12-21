package com.tidalgui.player;

import android.os.Build;
import java.util.Locale;

/** Offline fallback for device files and mirrors which don't supply the server's pinyin field. */
final class SearchPinyin {
    private static final int FIRST = 0x3400, LAST = 0x9FFF;
    private SearchPinyin() {}

    // One bounded cache of syllables, never the user's text. Keep references to newer
    // Android APIs inside a class only reached on Android 10 or later.
    private static final class Han {
        static final String[] cache = new String[LAST - FIRST + 1];
        static android.icu.text.Transliterator latin;
        static boolean unavailable;

        static synchronized String read(char c) {
            if (unavailable) return "";
            int slot = c - FIRST;
            if (cache[slot] != null) return cache[slot];
            try {
                if (latin == null) latin = android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII");
                String value = latin.transliterate(String.valueOf(c)).toLowerCase(Locale.ROOT);
                for (int j = 0; j < value.length(); j++) {
                    if (value.charAt(j) < 'a' || value.charAt(j) > 'z') return cache[slot] = "";
                }
                return cache[slot] = value;
            } catch (RuntimeException unsupported) {
                unavailable = true;
                return "";
            }
        }
    }

    static boolean hasHan(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= FIRST && c <= LAST) return true;
        }
        return false;
    }

    /** Preserve the original fields and their boundaries, including mixed Han/Latin titles. */
    static String expand(String normalized) {
        if (Build.VERSION.SDK_INT < 29 || !hasHan(normalized)) return normalized;
        StringBuilder key = new StringBuilder(normalized);
        StringBuilder full = new StringBuilder(), initials = new StringBuilder();
        boolean han = false, word = false;
        for (int i = 0; i <= normalized.length(); i++) {
            char c = i == normalized.length() ? '\n' : normalized.charAt(i);
            if (c == '\n') {
                if (han) {
                    // A server switch may interrupt a legacy upgrade between batches.
                    // Re-running it must not append existing aliases a second time.
                    if (normalized.indexOf(full.toString()) < 0) key.append('\n').append(full);
                    if (normalized.indexOf(initials.toString()) < 0) key.append('\n').append(initials);
                }
                full.setLength(0);
                initials.setLength(0);
                han = word = false;
            } else if (c >= FIRST && c <= LAST) {
                String syllable = Han.read(c);
                if (!syllable.isEmpty()) {
                    full.append(syllable);
                    initials.append(syllable.charAt(0));
                    han = true;
                }
                word = false;
            } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                full.append(c);
                if (!word) initials.append(c);
                word = true;
            } else word = false;
        }
        return key.toString();
    }
}
