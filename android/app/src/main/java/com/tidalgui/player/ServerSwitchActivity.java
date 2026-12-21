package com.tidalgui.player;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.TextView;
import android.widget.Toast;
import androidx.media3.common.util.UnstableApi;

/** Keep the process warm, but never run two account-bound players at the same time. */
@UnstableApi
public final class ServerSwitchActivity extends Activity {
    static final String TARGET = "target";
    private final Handler main = new Handler(Looper.getMainLooper());
    private long deadline;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView label = new TextView(this);
        label.setGravity(android.view.Gravity.CENTER);
        label.setText("正在切换媒体服务器…");
        setContentView(label);
        deadline = SystemClock.elapsedRealtime() + 4000;
        stopService(new Intent(this, PlaybackService.class));
    }

    @Override protected void onResume() {
        super.onResume();
        main.post(reopen);
    }

    private final Runnable reopen = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            String target = getIntent().getStringExtra(TARGET);
            if ((ServerProfiles.current().saving || PlaybackService.activeInstance != null)
                    && SystemClock.elapsedRealtime() < deadline) {
                main.postDelayed(this, 16);
                return;
            }
            if (ServerProfiles.current().saving || PlaybackService.activeInstance != null
                    || !ServerProfiles.list(ServerSwitchActivity.this).containsKey(target)) {
                MediaServerClient.state().leaving = false;
                PlaybackService previous = PlaybackService.activeInstance;
                if (previous != null) previous.resumeAfterCancelledSwitch();
                Toast.makeText(ServerSwitchActivity.this, "播放服务仍在使用，已保留原音源", Toast.LENGTH_SHORT).show();
            } else {
                ServerProfiles.prefs(ServerSwitchActivity.this).edit()
                        .putString("selected", target).putBoolean("switched", true).apply();
                ServerProfiles.activate(target);
                PlayerNetwork.serverChanged();
            }
            startActivity(new Intent(ServerSwitchActivity.this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            finish();
        }
    };

    @Override protected void onPause() {
        main.removeCallbacks(reopen);
        super.onPause();
    }

    @Override public void onBackPressed() {
        // Complete the handoff before navigating away.
    }
}
