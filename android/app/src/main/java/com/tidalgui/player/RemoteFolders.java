package com.tidalgui.player;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Bookmarked WebDAV and SMB directories, so a folder can be opened again without browsing to it. */
final class RemoteFolders {
    private static final String PREFS = "remote_folders";
    private static final String KEY = "folders";

    static final class Folder {
        final String kind;
        final String serverId;
        final String path;
        final String name;
        final String serverName;

        Folder(String kind, String serverId, String path, String name, String serverName) {
            this.kind = kind;
            this.serverId = serverId == null ? "" : serverId;
            this.path = path == null ? "" : path;
            this.name = name == null || name.isEmpty() ? "目录" : name;
            this.serverName = serverName == null ? "" : serverName;
        }

        private Folder(JSONObject json) {
            this(json.optString("kind"), json.optString("serverId"), json.optString("path"),
                    json.optString("name"), json.optString("serverName"));
        }

        private JSONObject json() {
            JSONObject json = new JSONObject();
            try {
                json.put("kind", kind);
                json.put("serverId", serverId);
                json.put("path", path);
                json.put("name", name);
                json.put("serverName", serverName);
            } catch (Exception ignored) {}
            return json;
        }
    }

    static String normalize(String path) {
        if (path == null || path.isEmpty()) return "/";
        return path.endsWith("/") ? path : path + "/";
    }

    static List<Folder> load(Context context, String kind) {
        List<Folder> folders = new ArrayList<>();
        for (Folder folder : loadAll(context)) {
            if (kind.equals(folder.kind)) folders.add(folder);
        }
        return folders;
    }

    static boolean contains(Context context, String kind, String serverId, String path) {
        String wanted = normalize(path);
        for (Folder folder : load(context, kind)) {
            if (folder.serverId.equals(serverId) && normalize(folder.path).equalsIgnoreCase(wanted)) return true;
        }
        return false;
    }

    /** @return whether the folder is bookmarked after the change */
    static boolean toggle(Context context, Folder folder) {
        List<Folder> folders = loadAll(context);
        String wanted = normalize(folder.path);
        for (int i = 0; i < folders.size(); i++) {
            Folder existing = folders.get(i);
            if (existing.kind.equals(folder.kind) && existing.serverId.equals(folder.serverId)
                    && normalize(existing.path).equalsIgnoreCase(wanted)) {
                folders.remove(i);
                save(context, folders);
                return false;
            }
        }
        folders.add(folder);
        save(context, folders);
        return true;
    }

    static void remove(Context context, Folder folder) {
        List<Folder> folders = loadAll(context);
        String wanted = normalize(folder.path);
        for (int i = folders.size() - 1; i >= 0; i--) {
            Folder existing = folders.get(i);
            if (existing.kind.equals(folder.kind) && existing.serverId.equals(folder.serverId)
                    && normalize(existing.path).equalsIgnoreCase(wanted)) {
                folders.remove(i);
            }
        }
        save(context, folders);
    }

    private static List<Folder> loadAll(Context context) {
        List<Folder> folders = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs(context).getString(KEY, "[]"));
            for (int i = 0; i < array.length(); i++) folders.add(new Folder(array.getJSONObject(i)));
        } catch (Exception ignored) {}
        return folders;
    }

    private static void save(Context context, List<Folder> folders) {
        JSONArray array = new JSONArray();
        for (Folder folder : folders) array.put(folder.json());
        prefs(context).edit().putString(KEY, array.toString()).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private RemoteFolders() {}
}
