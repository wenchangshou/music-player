package com.tidalgui.player;

import android.content.Context;
import android.graphics.Rect;
import android.view.View;

import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Cards are inflated ahead of the viewport. Count only those actually on screen
 * for two foreground samples, deduplicated per account, section and batch. */
@UnstableApi
final class RecommendationExposure {
    private static final int MAX_IDS = 30;
    private final List<Card> cards = new ArrayList<>();
    private final Map<String, Set<Long>> reported = new HashMap<>();
    private final Rect visible = new Rect();
    private String user = "", batch = "";
    private long lastSample;

    private static final class Card {
        final WeakReference<View> view;
        final long id;
        final String section;
        boolean shown;

        Card(View v, long id, String section) {
            this.view = new WeakReference<>(v);
            this.id = id;
            this.section = section;
        }
    }

    void reset(String user, String batch) {
        cards.clear();
        if (!user.equals(this.user) || !batch.equals(this.batch)) reported.clear();
        this.user = user;
        this.batch = batch;
        lastSample = 0;
    }

    void watch(View view, CloudPersonal.Shelf shelf, TidalClient.Track track) {
        CloudPersonal.Origin origin = shelf.origins.get(track);
        if (origin != null && origin.batch.equals(batch))
            cards.add(new Card(view, track.id, shelf.exposureSection.isEmpty() ? origin.section : shelf.exposureSection));
    }

    void sample(MainActivity ui, long now) {
        if (cards.isEmpty() || now - lastSample < 550) return;
        boolean continuous = now - lastSample < 1300;
        lastSample = now;
        Map<String, List<Long>> send = new HashMap<>();
        for (Card card : cards) {
            View view = card.view.get();
            Set<Long> seen = reported.computeIfAbsent(card.section, key -> new HashSet<>());
            if (view == null || seen.contains(card.id)) continue;
            boolean shown = view.isShown() && view.getGlobalVisibleRect(visible)
                    && visible.width() * visible.height() * 2 >= view.getWidth() * view.getHeight();
            if (shown && continuous && card.shown && seen.add(card.id))
                send.computeIfAbsent(card.section, key -> new ArrayList<>()).add(card.id);
            card.shown = shown;
        }
        if (send.isEmpty() || !user.equals(CloudPersonal.account(ui))) return;
        Context app = ui.getApplicationContext();
        String listener = user, batchId = batch;
        ui.worker.execute(ServerProfiles.scoped(() -> {
            for (Map.Entry<String, List<Long>> entry : send.entrySet()) {
                List<Long> ids = entry.getValue();
                for (int i = 0; i < ids.size(); i += MAX_IDS) {
                    try {
                        CloudPersonal.request(app, listener, new JSONObject()
                                .put("op", "library").put("action", "personal-seen")
                                .put("section", entry.getKey()).put("batchId", batchId)
                                .put("ids", new JSONArray(ids.subList(i, Math.min(i + MAX_IDS, ids.size())))));
                    } catch (Exception offline) {
                        // Views are best-effort. Never replay stale impressions after a learning pause.
                        return;
                    }
                }
            }
        }));
    }
}
