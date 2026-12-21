package com.tidalgui.player;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;
import androidx.media3.common.util.UnstableApi;

/**
 * Obsidian & Brushed Gold Android Home Screen Playback Control Widget.
 */
@UnstableApi
public final class MusicWidgetProvider extends AppWidgetProvider {
    static final String ACTION_PREV = "com.tidalgui.player.WIDGET_PREV";
    static final String ACTION_TOGGLE = "com.tidalgui.player.WIDGET_TOGGLE";
    static final String ACTION_NEXT = "com.tidalgui.player.WIDGET_NEXT";

    @Override
    public void onUpdate(Context context, AppWidgetManager appWidgetManager, int[] appWidgetIds) {
        PlaybackService svc = PlaybackService.activeInstance;
        TidalClient.Track cur = svc != null ? svc.current() : null;
        boolean playing = svc != null && svc.isPlaying();
        for (int id : appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildViews(context, cur, playing));
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (intent == null || intent.getAction() == null) return;
        String act = intent.getAction();
        if (!ACTION_PREV.equals(act) && !ACTION_TOGGLE.equals(act) && !ACTION_NEXT.equals(act)) return;
        PlaybackService svc = PlaybackService.activeInstance;
        if (svc != null) {
            if (ACTION_PREV.equals(act)) svc.previous();
            else if (ACTION_NEXT.equals(act)) svc.next();
            else svc.toggle();
            updateAll(context, svc.current(), svc.isPlaying());
        } else {
            // Wake app if PlaybackService is not currently running
            Intent open = new Intent(context, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(open);
        }
    }

    static void updateAll(Context context, TidalClient.Track track, boolean playing) {
        if (context == null) return;
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(context);
            ComponentName cn = new ComponentName(context, MusicWidgetProvider.class);
            int[] ids = mgr.getAppWidgetIds(cn);
            if (ids == null || ids.length == 0) return;
            RemoteViews rv = buildViews(context, track, playing);
            for (int id : ids) {
                mgr.updateAppWidget(id, rv);
            }
        } catch (Throwable ignored) {}
    }

    private static RemoteViews buildViews(Context context, TidalClient.Track track, boolean playing) {
        RemoteViews rv = new RemoteViews(context.getPackageName(), R.layout.widget_player);
        if (track != null) {
            rv.setTextViewText(R.id.widget_title, track.title != null && !track.title.isEmpty() ? track.title : "听音室");
            String sub = track.artist != null ? track.artist : "";
            if (track.album != null && !track.album.isEmpty()) {
                sub = sub.isEmpty() ? track.album : (sub + " · " + track.album);
            }
            rv.setTextViewText(R.id.widget_artist, sub.isEmpty() ? "Hi-Res 无损听音室" : sub);
        } else {
            rv.setTextViewText(R.id.widget_title, "听音室 · Hi-Res");
            rv.setTextViewText(R.id.widget_artist, "点击打开听音室开始聆听");
        }
        rv.setTextViewText(R.id.widget_toggle, playing ? "⏸" : "▶");

        Intent open = new Intent(context, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                context, 100, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        rv.setOnClickPendingIntent(R.id.widget_root, openPi);
        rv.setOnClickPendingIntent(R.id.widget_prev, actionIntent(context, ACTION_PREV, 101));
        rv.setOnClickPendingIntent(R.id.widget_toggle, actionIntent(context, ACTION_TOGGLE, 102));
        rv.setOnClickPendingIntent(R.id.widget_next, actionIntent(context, ACTION_NEXT, 103));
        return rv;
    }

    private static PendingIntent actionIntent(Context context, String action, int code) {
        Intent i = new Intent(context, MusicWidgetProvider.class);
        i.setAction(action);
        return PendingIntent.getBroadcast(
                context, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
