package com.tidalgui.player;

import android.app.AlertDialog;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.util.UnstableApi;

import static com.tidalgui.player.ListeningRoomColors.GOLD;
import static com.tidalgui.player.ListeningRoomColors.INK;
import static com.tidalgui.player.ListeningRoomColors.MUTED;
import static com.tidalgui.player.ListeningRoomColors.SURFACE;

/** Same credit line on album pages, featured recordings and either side of an A/B comparison. */
@UnstableApi
final class ClassicalReleaseScreens {
    private ClassicalReleaseScreens() {}

    static void add(MainActivity ui, LinearLayout parent, ClassicalRelease release, String summary) {
        if (summary.isEmpty()) return;
        TextView line = ui.text(summary, 12, release == null ? MUTED : GOLD, false);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setFontFeatureSettings("tnum");
        line.setPadding(0, ui.dp(4), 0, ui.dp(4));
        if (release != null) {
            line.setMinimumHeight(ui.dp(40));
            line.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
                    new PlayerIcon("forward", GOLD, ui.dp(16)), null);
            line.setCompoundDrawablePadding(ui.dp(4));
            line.setContentDescription("查看唱片资料与来源，" + summary);
            line.setFocusable(true);
            line.setOnClickListener(v -> show(ui, release, summary));
        }
        parent.addView(line, new LinearLayout.LayoutParams(-1, -2));
    }

    private static void show(MainActivity ui, ClassicalRelease release, String summary) {
        LinearLayout body = ui.column();
        body.setBackgroundColor(SURFACE);
        body.setPadding(ui.dp(22), ui.dp(16), ui.dp(22), ui.dp(6));
        TextView album = ui.text(release.album, 16, INK, true);
        album.setTextIsSelectable(true);
        body.addView(album);
        TextView details = ui.text(summary, 13, GOLD, false);
        details.setPadding(0, ui.dp(6), 0, ui.dp(10));
        body.addView(details);
        if (!release.note.isEmpty()) {
            TextView note = ui.text(release.note, 14, INK, false);
            note.setLineSpacing(ui.dp(3), 1.05f);
            note.setTextIsSelectable(true);
            body.addView(note);
        }
        LinearLayout links = ui.row();
        ClassicalArtistScreens.addLink(ui, links, "唱片来源", release.source);
        if (!release.recorded.isEmpty() && !release.recordedSource.equals(release.source)) {
            ClassicalArtistScreens.addLink(ui, links, "录音资料来源", release.recordedSource);
        }
        body.addView(links);
        ScrollView scroll = new ScrollView(ui);
        scroll.addView(body);
        new AlertDialog.Builder(ui).setTitle("唱片资料").setView(scroll).setPositiveButton("关闭", null).show();
    }
}
