package com.tidalgui.player;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.text.format.Formatter;
import android.widget.EditText;
import androidx.media3.common.util.UnstableApi;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Only app-owned directories are eligible for automatic cache eviction. */
final class StorageLocations {
    static final String AUDIO = "cloud_offline_cache";
    static final String CLASSICAL = "cloud_classical_offline";
    static final String ART = "local-artwork-v1";
    private static volatile StorageLocations art;

    static String directory(String type) {
        return ART.equals(type) ? type : ServerProfiles.key(type);
    }
    final File[] dirs;
    final File target;
    final String label;

    static StorageLocations get(Context ctx, String type) {
        StorageLocations current = AUDIO.equals(type) ? ServerProfiles.current().audio : CLASSICAL.equals(type) ? ServerProfiles.current().classical : art;
        return current != null ? current : refresh(ctx, type);
    }

    static synchronized StorageLocations refresh(Context ctx, String type) {
        StorageLocations locations = new StorageLocations(ctx, directory(type));
        if (AUDIO.equals(type)) ServerProfiles.current().audio = locations;
        else if (CLASSICAL.equals(type)) ServerProfiles.current().classical = locations;
        else art = locations;
        return locations;
    }

    private static List<File> roots(Context ctx, String type) {
        boolean covers = ART.equals(type);
        List<File> roots = new ArrayList<>();
        roots.add(covers ? ctx.getCacheDir() : ctx.getFilesDir());
        File[] external = covers ? ctx.getExternalCacheDirs() : ctx.getExternalFilesDirs(null);
        for (File root : external) {
            if (root != null && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(root))
                    && !roots.contains(root)) roots.add(root);
        }
        return roots;
    }

    private static String name(Context ctx, File root, int i) {
        if (i == 0) return "应用内部存储";
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            android.os.storage.StorageVolume vol = ctx.getSystemService(android.os.storage.StorageManager.class)
                    .getStorageVolume(root);
            if (vol != null) return vol.getDescription(ctx);
        }
        return Environment.isExternalStorageRemovable(root) ? "可移动存储" : "手机共享存储";
    }

    private StorageLocations(Context ctx, String type) {
        SharedPreferences prefs = ctx.getSharedPreferences("storage_locations", 0);
        List<File> roots = roots(ctx, type);
        File original = new File(roots.get(0), type);
        String choice = prefs.getString(type, original.getPath());
        Set<String> history = prefs.getStringSet(type + "_history", java.util.Collections.emptySet());
        LinkedHashSet<File> known = new LinkedHashSet<>();
        known.add(original);
        String title = null;
        for (int i = 0; i < roots.size(); i++) {
            File base = new File(roots.get(i), type);
            for (String path : history) {
                File file = new File(path);
                if (file.equals(base) || base.equals(file.getParentFile())) known.add(file);
            }
            File selected = new File(choice);
            if (selected.equals(base) || base.equals(selected.getParentFile())) {
                title = name(ctx, roots.get(i), i) + (selected.equals(base) ? "" : " / " + selected.getName());
                known.add(selected);
            }
        }
        target = title == null ? original : new File(choice);
        label = title == null ? "存储不可用，暂用内部存储" : title;
        LinkedHashSet<File> ordered = new LinkedHashSet<>();
        ordered.add(target);
        ordered.addAll(known);
        dirs = ordered.toArray(new File[0]);
    }

    @UnstableApi
    static void choose(MainActivity ui, String type) {
        List<File> roots = roots(ui, type);
        String[] labels = new String[roots.size()];
        for (int i = 0; i < roots.size(); i++) {
            File root = roots.get(i);
            labels[i] = name(ui, root, i) + " · 可用 " + Formatter.formatShortFileSize(ui, root.getUsableSpace());
        }
        new AlertDialog.Builder(ui).setTitle(ART.equals(type) ? "封面缓存目录" : CLASSICAL.equals(type) ? "古典音乐离线目录" : "标准音乐离线目录")
                .setItems(labels, (d, i) -> folder(ui, type, new File(roots.get(i), directory(type))))
                .setNegativeButton("取消", null).show();
    }

    @UnstableApi
    private static void folder(MainActivity ui, String type, File base) {
        EditText input = new EditText(ui);
        input.setSingleLine();
        input.setHint("子目录名（留空使用默认目录）");
        File current = get(ui, type).target;
        if (base.equals(current.getParentFile())) input.setText(current.getName());
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("设置应用专属目录")
                .setMessage(base.getPath() + "\n只改变新文件的保存位置，旧文件仍可读取。卸载应用会清除这些文件。")
                .setView(input).setNegativeButton("取消", null).setPositiveButton("保存", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String leaf = input.getText().toString().trim();
            if (leaf.startsWith(".") || leaf.contains("/") || leaf.contains("\\") || leaf.length() > 64) {
                input.setError("请输入单个目录名，不能以点开头");
                return;
            }
            File dir = leaf.isEmpty() ? base : new File(base, leaf);
            try {
                if ((!dir.isDirectory() && !dir.mkdirs()) || !dir.canWrite()
                        || (!leaf.isEmpty() && !base.getCanonicalFile().equals(dir.getCanonicalFile().getParentFile()))) {
                    throw new IOException();
                }
                File probe = File.createTempFile("test-", ".tmp", dir);
                probe.delete();
            } catch (IOException | SecurityException e) {
                input.setError("无法写入此目录，请重新选择");
                return;
            }
            SharedPreferences prefs = ui.getSharedPreferences("storage_locations", 0);
            String name = directory(type);
            String key = name + "_history";
            Set<String> paths = new LinkedHashSet<>(prefs.getStringSet(key, java.util.Collections.emptySet()));
            paths.add(dir.getPath());
            prefs.edit().putString(name, dir.getPath()).putStringSet(key, paths).apply();
            refresh(ui, type);
            if (ART.equals(type)) ui.artwork.refreshStorage();
            else CloudOfflineCache.changed();
            dialog.dismiss();
            ui.render();
        });
    }
}
