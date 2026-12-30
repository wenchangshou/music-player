package com.tidalgui.player;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Build;
import android.widget.RemoteViews;

import androidx.media3.common.util.UnstableApi;

/**
 * Obsidian &amp; Brushed Gold Android Home Screen Playback Control Widget.
 * Renders cached album artwork and supports cold-start foreground service resume.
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
            return;
        }
        // Cold-start foreground service resume when a persisted queue exists, otherwise open MainActivity.
        if (hasSavedQueue(context)) {
            try {
                Intent start = new Intent(context, PlaybackService.class)
                        .setAction(PlaybackService.ACTION_WIDGET_CMD)
                        .putExtra(PlaybackService.EXTRA_WIDGET_CMD, act);
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(start);
                } else {
                    context.startService(start);
                }
                return;
            } catch (Throwable ignored) {
                // Fall back to launching UI if the OS blocks background foreground-service start.
            }
        }
        Intent open = new Intent(context, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            context.startActivity(open);
        } catch (Throwable ignored) {}
    }

    private static boolean hasSavedQueue(Context context) {
        try {
            SharedPreferences sp = context.getSharedPreferences("tidal", Context.MODE_PRIVATE);
            return sp.getInt(ServerProfiles.key("queueIndex"), -1) >= 0;
        } catch (Throwable ignored) {
            return false;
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
            Bitmap art = ArtworkLoader.cachedSessionBitmap(track);
            if (art != null && !art.isRecycled()) {
                rv.setImageViewBitmap(R.id.widget_icon, scaleWidgetArt(art));
            } else {
                rv.setImageViewResource(R.id.widget_icon, R.drawable.player_icon);
            }
        } else {
            rv.setTextViewText(R.id.widget_title, "听音室 · Hi-Res");
            rv.setTextViewText(R.id.widget_artist, "点击打开听音室开始聆听");
            rv.setImageViewResource(R.id.widget_icon, R.drawable.player_icon);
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

    /** Keeps widget RemoteViews IPC payloads tiny (&lt; 160×160) to avoid Binder TransactionTooLargeException. */
    private static Bitmap scaleWidgetArt(Bitmap src) {
        int maxEdge = 160;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= maxEdge && h <= maxEdge) return src;
        float ratio = Math.min(maxEdge / (float) Math.max(1, w), maxEdge / (float) Math.max(1, h));
        return Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * ratio)),
                Math.max(1, Math.round(h * ratio)), true);
    }

    private static PendingIntent actionIntent(Context context, String action, int code) {
        Intent i = new Intent(context, MusicWidgetProvider.class);
        i.setAction(action);
        return PendingIntent.getBroadcast(
                context, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
