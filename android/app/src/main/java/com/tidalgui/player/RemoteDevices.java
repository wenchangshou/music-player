package com.tidalgui.player;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Remote control of the other players signed in to the same player account.
 * While a device is selected, the mini player, Now Playing and the queue show and control it.
 * All public members are used on the main thread; network calls run on one worker thread, so
 * commands reach the device in the order they were made.
 */
@androidx.media3.common.util.UnstableApi
final class RemoteDevices {
    static final class Device {
        String id = "", name = "", platform = "", version = "";
        boolean online, self;
        int queueTotal, volume = -1, index = -1;
        Object revision;
        boolean loading, supportsPause, fixedVolume;
        long nowId, positionMs, durationMs;
        boolean seekable, transferable;
        String nowTitle = "", nowArtist = "", nowCover = "";
        boolean hasNow, nowPlaying, nowCloud;
        /** Seconds since the device last reached the relay, or -1 if not since the relay started. */
        long lastSeenAgo = -1;

        boolean android() { return "android".equals(platform); }
        boolean sessionPlayer() { return "web".equals(platform) || id.startsWith("web-"); }

        String lastSeenLabel() {
            if (lastSeenAgo < 0) return "最近未连接";
            if (lastSeenAgo < 60) return "刚刚在线";
            if (lastSeenAgo < 3600) return lastSeenAgo / 60 + " 分钟前在线";
            if (lastSeenAgo < 86400) return lastSeenAgo / 3600 + " 小时前在线";
            return lastSeenAgo / 86400 + " 天前在线";
        }
        String platformLabel() {
            if (android()) return "Android";
            if ("web".equals(platform)) return "浏览器";
            if ("desktop".equals(platform)) return "电脑客户端";
            return "播放器";
        }

        static Device parse(JSONObject item) {
            Device d = new Device();
            d.id = item.optString("id");
            d.platform = item.optString("platform");
            d.name = item.optString("name").trim();
            if (d.name.isEmpty()) d.name = d.platformLabel();
            d.version = item.optString("version");
            d.online = item.optBoolean("online");
            d.self = item.optBoolean("self");
            d.queueTotal = item.optInt("queueTotal");
            d.index = item.optInt("rawIndex", -1);
            d.revision = item.opt("revision");
            d.loading = item.optBoolean("loading");
            d.durationMs = Math.max(0, item.optLong("durationMs"));
            d.positionMs = Math.max(0, Math.min(item.optLong("positionMs"), d.durationMs));
            d.seekable = item.optBoolean("seekable") && d.durationMs > 0 && !d.loading;
            d.supportsPause = item.optBoolean("supportsPause", d.sessionPlayer());
            d.fixedVolume = !item.optBoolean("volumeControllable", true);
            if (!d.fixedVolume) d.volume = Math.max(-1, Math.min(100, item.optInt("volume", -1)));
            d.lastSeenAgo = item.optLong("lastSeenAgo", -1);
            JSONObject now = item.optJSONObject("nowPlaying");
            if (now != null) {
                d.hasNow = true;
                d.nowId = now.optLong("id");
                String kind = now.optString("kind");
                d.nowCloud = sharedTrack(now, d.sessionPlayer());
                d.transferable = d.index >= 0 && (d.nowId > 0 && !"local".equals(kind)
                        && !"smb".equals(kind) && !"webdav".equals(kind)
                        || d.nowCloud);
                d.nowTitle = now.optString("title");
                d.nowArtist = now.optString("artist");
                d.nowCover = remoteCover(now, d.sessionPlayer());
                d.nowPlaying = now.optBoolean("playing", item.optBoolean("playing"));
            }
            return d;
        }

        JSONObject playbackCommand() throws org.json.JSONException {
            if (!online || !hasNow || !supportsPause) return null;
            return guarded(nowPlaying ? "pause" : "resume");
        }

        JSONObject seekCommand(long ms) throws org.json.JSONException {
            if (!online || !hasNow || !seekable) return null;
            return guarded("seek").put("ms", Math.max(0, Math.min(durationMs, ms)));
        }

        boolean sameCurrent(Device other) {
            return other != null && other.online && id.equals(other.id) && hasNow && other.hasNow
                    && nowId == other.nowId && index == other.index && java.util.Objects.equals(revision, other.revision);
        }

        JSONObject guarded(String op) throws org.json.JSONException {
            JSONObject command = new JSONObject().put("op", op);
            if (nowId != 0) command.put("expectedTrackId", nowId);
            if (index >= 0) command.put("expectedIndex", index);
            if (revision != null && revision != JSONObject.NULL) command.put("revision", revision);
            return command;
        }
    }

    // Local files and server songs both have negative ids. Only the server player or an
    // explicit cloud marker lets us look up that id in the controller's shared library.
    static boolean sharedTrack(JSONObject item, boolean serverPlayer) {
        long id = item.optLong("id");
        return id < 0 && (serverPlayer || "cloud".equals(item.optString("kind")) || item.optLong("cloudId") == id);
    }

    static String remoteCover(JSONObject item, boolean serverPlayer) {
        String cover = item.optString("cover").trim();
        String origin = ServerProfiles.origin();
        boolean cloud = sharedTrack(item, serverPlayer);
        if (cover.startsWith("/artwork/m/") || cover.startsWith("/artwork/r/")) return origin + cover;
        if (cover.startsWith("https://") || TidalClient.homeArtwork(cover, origin)
                || cover.matches("[0-9a-fA-F-]{36}")) return cover;
        return cloud ? origin + "/api/artwork/" + item.optLong("id") : "";
    }

    static final class Track {
        String title = "", artist = "", album = "", cover = "";
        /** TIDAL track id, or 0 for other sources. */
        long tidalId;
        boolean cloud;
        /** Where the audio comes from: "TIDAL", "网易云" or "本地音乐". */
        String source = "";
        /** The id the device knows this track by (negative for its local files). */
        long id;

        // Do not copy a peer's stream URL, credentials or file path. The same-server stream
        // identity also lets the normal local lyric reader use its offline cache before HTTP.
        TidalClient.Track metadata() throws Exception {
            JSONObject value = new JSONObject().put("id", id).put("title", title)
                    .put("artist", new JSONObject().put("name", artist))
                    .put("album", new JSONObject().put("title", album).put("cover", cover));
            if (cloud) value.put("webdav_url", ServerProfiles.origin() + "/api/stream/" + id);
            return new TidalClient.Track(value);
        }

        boolean transferable() {
            return cloud || tidalId > 0 || NeteaseClient.owns(id) || QobuzClient.owns(id);
        }
    }

    static final class State {
        final List<Track> queue = new ArrayList<>();
        Object revision = JSONObject.NULL;
        long transportRevision;
        int index = -1, queueOffset, queueTotal;
        boolean sessionPlayer, supportsPause, fixedVolume;
        boolean playing, actualPlaying, loading, seekable, shuffle;
        /** 0 = off, 1 = queue, 2 = single track (the relay's convention). */
        int repeat;
        long positionMs, durationMs;
        long received;
        String error = "", quality = "";
        /** Media volume 0–100, or -1 when the device does not report one. */
        int volume = -1;
        /** Quality the device asks for, e.g. "LOSSLESS"; empty when unknown. */
        String requested = "";
        /** Storage path of the current track when it is a local file on the device. */
        String sourcePath = "";
        /** 网易云 level the device asks for, e.g. "jymaster"; empty when unknown. */
        String requestedNetease = "";
        /** The device is signed in to TIDAL and lets this one browse and download through it. */
        boolean lendsTidal;
        /** The device is signed in to TIDAL, whether or not it lends the login. */
        boolean tidalLoggedIn;
        /** The device is signed in to 网易云 and lets this one read its account through it. */
        boolean lendsNetease;
        /** The device runs downloads for this one and lists them. */
        boolean downloads;
        /** The device exposes its library to remote controllers. */
        boolean hasLibrary;
        /** Changes when the device's downloads or music files change (Android devices only). */
        String filesRevision = "";

        Track current() { return index >= 0 && index < queue.size() ? queue.get(index) : null; }

        boolean sameCurrent(State other) {
            return other != null && current() != null && other.current() != null && current().id == other.current().id
                    && current().cloud == other.current().cloud
                    && queueOffset + index == other.queueOffset + other.index && revision.equals(other.revision);
        }

        long position() {
            long position = positionMs;
            if (playing && !loading) position += SystemClock.elapsedRealtime() - received;
            return durationMs > 0 ? Math.min(position, durationMs) : position;
        }

        boolean hasNext() { return (index >= 0 && queueOffset + index + 1 < queueTotal) || repeat != 0 || shuffle; }

        // The relay sends a window around the current track. Playback commands use absolute indices.
        JSONObject queueCommand(String op, int at, int to) throws org.json.JSONException {
            JSONObject body = new JSONObject().put("op", op).put("revision", revision).put("index", queueOffset + at);
            if ("move".equals(op)) body.put("from", queueOffset + at).put("to", queueOffset + to);
            return body;
        }

        void guardCurrent(JSONObject command) throws org.json.JSONException {
            if (current() == null || command.has("expectedTrackId")) return;
            command.put("expectedTrackId", current().id).put("expectedIndex", queueOffset + index)
                    .put("revision", revision);
        }

        void predict(JSONObject command) {
            String op = command.optString("op");
            long now = position();
            if ("toggle".equals(op) || "pause".equals(op) || "resume".equals(op)) {
                positionMs = now;
                received = SystemClock.elapsedRealtime();
                playing = "toggle".equals(op) ? !playing : "resume".equals(op);
            } else if ("seek".equals(op)) {
                positionMs = command.optLong("ms", now);
                received = SystemClock.elapsedRealtime();
            } else if ("shuffle".equals(op)) shuffle = !shuffle;
            else if ("repeat".equals(op)) repeat = (repeat + 1) % 3;
            else if ("volume".equals(op)) volume = command.optInt("value", volume);
            else if ("quality".equals(op)) {
                String value = command.optString("value", requested);
                if (value.startsWith("netease:")) requestedNetease = value.substring(8);
                else requested = value;
            }
            else if (("clear".equals(op) || "clear-upcoming".equals(op)) && index >= -1 && index + 1 < queue.size()) {
                queue.subList(index + 1, queue.size()).clear();
                queueTotal = queueOffset + queue.size();
            }
        }

        static State parse(JSONObject value) {
            return parse(value, SystemClock.elapsedRealtime());
        }

        static State parse(JSONObject value, long received) {
            JSONArray items = value == null ? null : value.optJSONArray("queue");
            if (items == null) return null;
            State state = new State();
            state.received = received;
            state.sessionPlayer = value.optBoolean("remotePlayer") || value.optBoolean("webPlayer");
            state.supportsPause = state.sessionPlayer || value.optBoolean("supportsPause");
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                // Skipping a bad entry shifts every following queue command onto a different song.
                if (item == null) return null;
                Track track = new Track();
                track.title = item.optString("title");
                track.artist = item.optString("artist");
                track.album = item.optString("album");
                long id = item.optLong("id");
                track.id = id;
                String kind = item.optString("kind", "本地音乐".equals(item.optString("source")) ? "local" : "tidal");
                track.cloud = sharedTrack(item, state.sessionPlayer);
                track.cover = remoteCover(item, state.sessionPlayer);
                track.tidalId = id > 0 && "tidal".equals(kind) && !NeteaseClient.owns(id) && !QobuzClient.owns(id) ? id : 0;
                track.source = track.cloud ? "云端曲库" : item.optString("source",
                        id < 0 || "local".equals(kind) ? "本地音乐" : NeteaseClient.owns(id) ? "网易云"
                        : QobuzClient.owns(id) ? "Qobuz" : "TIDAL");
                state.queue.add(track);
            }
            state.revision = value.isNull("revision") ? value.opt("queueRevision") : value.opt("revision");
            if (state.revision == null) state.revision = JSONObject.NULL;
            state.transportRevision = value.optLong("remoteSeekRevision", -1);
            state.queueOffset = Math.max(0, value.optInt("queueOffset"));
            state.queueTotal = Math.max(value.optInt("queueTotal"), state.queueOffset + state.queue.size());
            state.index = value.optInt("index", -1);
            if (state.index < -1 || state.index >= state.queue.size()) return null;
            // The relay can update the current cover without resending the whole queue.
            JSONObject now = value.optJSONObject("nowPlaying");
            Track current = state.current();
            if (now != null && current != null && current.id == now.optLong("id")) {
                if (sharedTrack(now, state.sessionPlayer)) {
                    current.cloud = true;
                    current.source = "云端曲库";
                }
                String latest = remoteCover(now, current.cloud);
                if (!latest.isEmpty() && (current.cover.isEmpty() || !now.optString("cover").isEmpty())) {
                    current.cover = latest;
                }
            }
            state.playing = value.optBoolean("playing");
            state.loading = value.optBoolean("loading");
            state.actualPlaying = value.optBoolean("actualPlaying", !state.sessionPlayer && state.playing && !state.loading);
            state.positionMs = value.optLong("position");
            state.durationMs = value.optLong("duration");
            state.seekable = value.optBoolean("seekable", state.sessionPlayer && state.durationMs > 0);
            state.shuffle = value.optBoolean("shuffle");
            state.repeat = Math.max(0, Math.min(2, value.optInt("repeat")));
            state.error = value.isNull("error") ? "" : value.optString("error");
            state.requested = state.sessionPlayer ? "" : value.optString("requestedQuality");
            state.sourcePath = value.optString("sourcePath");
            state.requestedNetease = value.optString("requestedNetease");
            state.filesRevision = value.optString("filesRevision");
            state.tidalLoggedIn = value.optBoolean("loggedIn");
            JSONArray features = value.optJSONArray("features");
            for (int i = 0; features != null && i < features.length(); i++) {
                if ("tidal".equals(features.optString(i))) state.lendsTidal = value.optBoolean("loggedIn");
                if ("downloads".equals(features.optString(i))) state.downloads = true;
                if ("netease".equals(features.optString(i))) state.lendsNetease = true;
                if ("library".equals(features.optString(i))) state.hasLibrary = true;
            }
            state.fixedVolume = !value.optBoolean("volumeControllable", true);
            double volume = value.optDouble("volume", -1);
            if (!state.fixedVolume && volume >= 0) state.volume = (int) Math.round(Math.min(100, volume));
            if (!state.loading && state.current() != null) state.quality = reportedQuality(value);
            return state;
        }

        static String reportedQuality(JSONObject value) {
            if (!value.isNull("audioSummary")) return value.optString("audioSummary");
            // Desktop and older Android players send the provider tier and a free-text resolution.
            String actual = value.isNull("actualQuality") ? "" : value.optString("actualQuality").trim();
            String resolution = value.isNull("resolution") ? "" : value.optString("resolution").trim();
            String quality = AudioSpec.reported("", actual, 0, 0, 0).badge;
            if (quality.isEmpty() && !"本地文件".equals(actual) && !"SMB".equals(actual) && !"WebDAV".equals(actual)) {
                quality = actual;
            }
            if (resolution.isEmpty()) return quality;
            return quality.isEmpty() ? resolution : quality + " · " + resolution;
        }
    }

    private final String origin;
    private final String key;
    private final Runnable listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor(ServerProfiles.workers());
    private final ArrayDeque<JSONObject> commands = new ArrayDeque<>();
    private boolean running, commandBusy, stateBusy, devicesBusy;
    private volatile boolean closed;
    private long lastDevices, lastState, lastVolumeCommand;
    /** Longer waits after failed device lists (no network), up to a minute; reset by success. */
    private long devicesBackoff;
    private volatile int generation;

    volatile List<Device> devices = Collections.emptyList();
    boolean devicesLoaded;
    boolean zoneTransfer;
    String devicesError = "";
    String target;
    State state;
    boolean reconnecting;
    String error = "";
    /** Last command failure, shown once by the activity. */
    String notice = "";

    RemoteDevices(String origin, String key, Runnable listener) {
        this.origin = origin;
        this.key = key;
        this.listener = listener;
    }

    private final Runnable loop = new Runnable() {
        @Override public void run() {
            if (!running || closed) return;
            long now = SystemClock.elapsedRealtime();
            if (!devicesBusy && now - lastDevices >= Math.max(target != null ? 3000 : 6000, devicesBackoff)) fetchDevices();
            if (target != null) {
                if (!commandBusy && !stateBusy && !commands.isEmpty()) dispatch();
                else if (!commandBusy && !stateBusy && commands.isEmpty() && now - lastState >= 1000) fetchState();
            }
            main.postDelayed(this, 250);
        }
    };

    /** Poll while the activity is visible. */
    void resume() {
        if (closed || running) return;
        running = true;
        lastDevices = 0;
        devicesBackoff = 0;
        main.post(loop);
    }

    void pause() {
        running = false;
        main.removeCallbacks(loop);
    }

    void close() {
        closed = true;
        pause();
        network.shutdownNow();
    }

    void refreshSoon() {
        lastDevices = 0;
        devicesBackoff = 0;
    }

    boolean active() { return target != null; }

    Device targetDevice() {
        return findDevice(target);
    }

    Device selfDevice() {
        for (Device device : devices) if (device.self) return device;
        return null;
    }

    boolean available(String id) {
        Device device = findDevice(id);
        return device != null && device.online && !device.self && !(reconnecting && device.id.equals(target));
    }

    Device findDevice(String id) {
        for (Device device : devices) if (device.id.equals(id)) return device;
        return null;
    }

    int generation() { return generation; }

    String targetName() {
        Device device = targetDevice();
        return device == null ? "远程设备" : device.name;
    }

    void select(String id) {
        if (id != null && id.equals(target) || id == null && target == null) return;
        target = id;
        reconnecting = false;
        state = null;
        error = "";
        notice = "";
        commands.clear();
        generation++;
        commandBusy = false;
        stateBusy = false;
        lastState = 0;
        lastVolumeCommand = 0;
        if (running && id != null) fetchState();
        listener.run();
    }

    int pending() { return commands.size() + (commandBusy ? 1 : 0); }

    String sendProblem() {
        return reconnecting ? "设备暂时离线，正在等待重连" : "遥控命令过多，请稍后再试";
    }

    /** Keep the selected target across short outages. Never replay stale commands on reconnect. */
    private void waitForReconnect(String problem) {
        error = problem;
        if (reconnecting) return;
        reconnecting = true;
        generation++;
        commands.clear();
        state = null;
        commandBusy = stateBusy = false;
        lastVolumeCommand = 0;
        notice = targetName() + " 暂时离线，正在等待重连";
    }

    boolean send(JSONObject command) {
        if (closed || target == null || reconnecting) return false;
        String op = command.optString("op");
        if ("volume".equals(op) && state != null && state.fixedVolume) return false;
        if (state != null && ("seek".equals(op) || "pause".equals(op) || "resume".equals(op))) {
            try {
                state.guardCurrent(command);
            } catch (org.json.JSONException invalid) {
                return false;
            }
        }
        // Coalesce consecutive slider / volume-key changes, never across another action.
        if (("volume".equals(op) || "seek".equals(op)) && !commands.isEmpty()
                && op.equals(commands.peekLast().optString("op"))) commands.removeLast();
        if (pending() >= 60) return false;
        if ("volume".equals(op)) lastVolumeCommand = SystemClock.elapsedRealtime();
        if (state != null) state.predict(command);
        commands.add(command);
        if (running && !commandBusy && !stateBusy) dispatch();
        listener.run();
        return true;
    }

    boolean send(String op) {
        try {
            if ("toggle".equals(op) && state != null && state.supportsPause) {
                op = state.playing ? "pause" : "resume";
            }
            return send(new JSONObject().put("op", op));
        } catch (org.json.JSONException impossible) {
            return false;
        }
    }

    private void fetchDevices() {
        devicesBusy = true;
        lastDevices = SystemClock.elapsedRealtime();
        int expected = generation;
        network.execute(() -> {
            List<Device> result = new ArrayList<>();
            String problem = "";
            boolean canTransfer = false;
            try {
                JSONObject response = request("GET", "/api/devices", null);
                JSONArray items = response.getJSONArray("devices");
                canTransfer = response.optBoolean("zoneTransfer");
                for (int i = 0; i < items.length(); i++) {
                    Device device = Device.parse(items.getJSONObject(i));
                    if (!device.id.isEmpty()) result.add(device);
                }
            } catch (Exception failure) {
                problem = CentralRelay.readable(failure);
            }
            String message = problem;
            boolean supportsTransfer = canTransfer;
            main.post(() -> {
                devicesBusy = false;
                if (closed) return;
                if (generation != expected) {
                    refreshSoon();
                    return;
                }
                if (message.isEmpty()) {
                    devices = result;
                    zoneTransfer = supportsTransfer;
                    devicesBackoff = 0;
                    devicesLoaded = true;
                    devicesError = "";
                    Device selected = targetDevice();
                    if (target != null && (selected == null || !selected.online)) {
                        waitForReconnect("设备暂时离线，正在等待重连");
                    }
                } else {
                    devicesError = message;
                    devicesBackoff = Math.min(60_000, Math.max(6_000, devicesBackoff * 2));
                }
                listener.run();
            });
        });
    }

    private void fetchState() {
        stateBusy = true;
        lastState = SystemClock.elapsedRealtime();
        int expected = generation;
        String device = target;
        network.execute(() -> {
            if (closed || expected != generation) return;
            State result = null;
            String problem = "";
            boolean gone = false;
            try {
                result = State.parse(request("GET", "/api/state?device=" + encode(device), null));
                if (result == null) problem = "设备状态无效";
            } catch (Exception failure) {
                gone = failure instanceof MissingDevice;
                problem = CentralRelay.readable(failure);
            }
            State parsed = result;
            String message = problem;
            boolean removed = gone;
            main.post(() -> {
                if (closed || expected != generation) return;
                stateBusy = false;
                if (removed) {
                    String previous = targetName();
                    select(null);
                    notice = previous + " 已关闭或移除，已切回本机";
                    refreshSoon();
                } else if (parsed != null) {
                    if (reconnecting) {
                        reconnecting = false;
                        notice = "已重新连接 " + targetName();
                        refreshSoon();
                    }
                    // Commands queued while this poll was in flight have already updated the UI.
                    if (commands.isEmpty()) applyParsed(parsed);
                    error = "";
                } else waitForReconnect(message);
                if (running && !commands.isEmpty()) dispatch();
                listener.run();
            });
        });
    }

    private void applyParsed(State parsed) {
        if (parsed == null) return;
        if (state != null) {
            // Echo / oscillation suppression: preserve recent user-set volume within 1200ms
            if (SystemClock.elapsedRealtime() - lastVolumeCommand < 1200 && state.volume >= 0 && parsed.volume >= 0) {
                parsed.volume = state.volume;
            }
            // Position monotonic smoothing during continuous playback of same track:
            // Remote poll hold + RTT can easily create 1.5s-3.5s apparent backward drift; never bounce backward for jitter.
            if (state.playing && parsed.playing && !state.loading && !parsed.loading
                    && state.sameCurrent(parsed) && state.transportRevision == parsed.transportRevision) {
                long currentEst = state.position();
                long drift = currentEst - parsed.positionMs;
                if (drift > 0 && drift < 3500) {
                    parsed.positionMs = currentEst;
                    parsed.received = SystemClock.elapsedRealtime();
                }
            }
        }
        state = parsed;
    }

    private void dispatch() {
        JSONObject command = commands.poll();
        if (command == null) return;
        commandBusy = true;
        int expected = generation;
        String device = target;
        JSONObject body = command;
        network.execute(() -> {
            if (closed || expected != generation) return;
            State result = null;
            String problem = "";
            try {
                result = control(device, body);
            } catch (Exception failure) {
                problem = CentralRelay.readable(failure);
            }
            State parsed = result;
            String message = problem;
            main.post(() -> {
                if (closed || expected != generation) return;
                commandBusy = false;
                lastState = SystemClock.elapsedRealtime();
                if (parsed != null) {
                    applyParsed(parsed);
                    for (JSONObject pending : commands) state.predict(pending);
                    error = "";
                    if (commands.isEmpty()) refreshSoon();
                }
                if (!message.isEmpty()) {
                    notice = message;
                    lastState = 0;
                    lastVolumeCommand = 0;
                }
                if (running && !commands.isEmpty()) dispatch();
                listener.run();
            });
        });
    }

    private State control(String device, JSONObject command) throws Exception {
        JSONObject result = controlRaw(device, command);
        return result == null ? null : State.parse(result);
    }

    interface Reply { void done(JSONObject result, String error); }

    /** The same transfer protocol as web and desktop. "browser" never identifies this phone. */
    static JSONObject transferCommand(String from, String to, long trackId, int absoluteIndex, Object revision)
            throws org.json.JSONException {
        return new JSONObject().put("op", "zones").put("action", "transfer")
                .put("from", from).put("to", to).put("expectedTrackId", trackId)
                .put("expectedIndex", absoluteIndex).put("revision", revision);
    }

    static boolean confirmedTransfer(JSONObject request, JSONObject reply) {
        return reply != null && reply.optBoolean("ok") && !reply.optBoolean("pending")
                && request.optString("from").equals(reply.optString("from"))
                && request.optString("to").equals(reply.optString("to"))
                && (reply.isNull("error") || reply.optString("error").isEmpty());
    }

    /** Ask the controlled device something, e.g. a page of its music library, and get its raw reply. */
    void query(JSONObject command, Reply reply) {
        query(target, command, reply);
    }

    /** Quick controls and transfers address a device without selecting it first. */
    void query(String device, JSONObject command, Reply reply) {
        if (closed || device == null) return;
        int expected = generation;
        if (reconnecting && device.equals(target)) {
            main.post(() -> {
                if (!closed && expected == generation) reply.done(null, "设备暂时离线，正在等待重连");
            });
            return;
        }
        network.execute(() -> {
            if (closed || expected != generation) return;
            JSONObject result = null;
            String problem = "";
            try {
                result = controlRaw(device, command);
                if (command.optBoolean("transfer") && "play-list".equals(command.optString("action"))) {
                    result = awaitLegacyPlayback(device, result, expected);
                }
                if (result == null) problem = "设备没有返回内容";
            } catch (Exception failure) {
                problem = CentralRelay.readable(failure);
            }
            JSONObject answer = result;
            String message = problem;
            main.post(() -> {
                if (!closed && expected == generation) reply.done(answer, message);
            });
        });
    }

    /** Old relays acknowledge loading before the audio engine has actually started. */
    private JSONObject awaitLegacyPlayback(String device, JSONObject receipt, int expected) throws Exception {
        State accepted = State.parse(receipt);
        if (accepted == null || accepted.current() == null || accepted.actualPlaying) return receipt;
        long deadline = SystemClock.elapsedRealtime() + 12_000;
        while (!closed && expected == generation && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(500);
            JSONObject response = request("GET", "/api/state?device=" + encode(device), null);
            State state = State.parse(response);
            if (!accepted.sameCurrent(state)) continue;
            if (!state.error.isEmpty()) throw new IOException(state.error);
            if (state.actualPlaying) return response;
        }
        throw new IOException("目标设备未确认播放");
    }

    /**
     * Ask the controlled device and wait for its reply on the calling thread, which must not be the
     * main thread. Used for TIDAL requests the device answers with its login.
     */
    JSONObject call(String device, JSONObject command) throws Exception {
        if (device == null) throw new IOException("尚未选择远程设备");
        if (closed) throw new IOException("远程连接已关闭");
        JSONObject result = controlRaw(device, command);
        if (result == null) throw new IOException("设备没有返回内容");
        return result;
    }

    private JSONObject controlRaw(String device, JSONObject command) throws Exception {
        // A device the relay lists as offline would only time out after 20 seconds.
        for (Device known : devices) {
            if (known.id.equals(device) && !known.online) {
                throw new IOException((known.name.isEmpty() ? "该设备" : known.name) + " 当前离线");
            }
        }
        if ("zones".equals(command.optString("op")) && "transfer".equals(command.optString("action"))) {
            JSONObject result = request("POST", "/api/control", command);
            if (!confirmedTransfer(command, result)) throw new IOException(result.optString("error", "目标设备未确认转移"));
            return result;
        }
        String suffix = "?device=" + encode(device);
        JSONObject reply = request("POST", "/api/control" + suffix, command);
        // Server-side mirrored library queries return the result directly with no need to poll /api/receipt.
        JSONObject immediate = reply.optJSONObject("result");
        if (immediate != null) {
            String failure = immediate.isNull("error") ? "" : immediate.optString("error");
            if (!failure.isEmpty()) throw new IOException(failure);
            return immediate;
        }
        String id = reply.optString("command");
        if (id.isEmpty()) id = reply.optString("id");
        if (id.isEmpty()) throw new IOException("后台未返回命令编号");
        // wait=1 lets the relay hold the request until the device answers; older relays answer at
        // once without "held", so pause between requests for them.
        long deadline = SystemClock.elapsedRealtime() + 20_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            JSONObject receipt = request("GET", "/api/receipt" + suffix + "&command=" + encode(id) + "&wait=1", null);
            if (receipt.optBoolean("pending")) {
                // An offline relay can return pending immediately, even with held=true.
                Thread.sleep(receipt.optBoolean("held") ? 150 : 500);
                continue;
            }
            JSONObject result = receipt.optJSONObject("result");
            if (result == null) return null;
            String failure = result.isNull("error") ? "" : result.optString("error");
            if (!failure.isEmpty()) throw new IOException(failure);
            return result;
        }
        throw new IOException("设备未及时响应");
    }

    /** End every other session of this player account, including web sessions. */
    void logoutOthers(Runnable done) {
        network.execute(() -> {
            String problem = "";
            try {
                request("POST", "/account/logout-others", new JSONObject());
            } catch (Exception failure) {
                problem = CentralRelay.readable(failure);
            }
            String message = problem;
            main.post(() -> {
                if (closed) return;
                if (message.isEmpty()) {
                    select(null);
                    List<Device> remaining = new ArrayList<>();
                    for (Device device : devices) if (device.self) remaining.add(device);
                    devices = remaining;
                    notice = "已退出其他所有设备，它们需要重新登录播放器账号";
                } else notice = message;
                lastDevices = 0;
                done.run();
            });
        });
    }

    void remove(String device, Runnable done) {
        network.execute(() -> {
            String problem = "";
            try {
                request("POST", "/account/remove-device", new JSONObject().put("id", device));
            } catch (Exception failure) {
                problem = CentralRelay.readable(failure);
            }
            String message = problem;
            main.post(() -> {
                if (closed) return;
                if (message.isEmpty()) {
                    if (device.equals(target)) select(null);
                    List<Device> remaining = new ArrayList<>();
                    for (Device item : devices) if (!item.id.equals(device)) remaining.add(item);
                    devices = remaining;
                    notice = "设备已移除，该设备需要重新登录播放器账号";
                } else notice = message;
                lastDevices = 0;
                done.run();
            });
        });
    }

    private static String encode(String value) throws java.io.UnsupportedEncodingException {
        return URLEncoder.encode(value, "UTF-8");
    }

    static final class MissingDevice extends IOException {
        MissingDevice(String message) { super(message); }
    }

    static IOException requestFailure(String path, int status, String message) {
        // Only a missing state endpoint ends remote mode. A song or library lookup can also be 404.
        if (path.startsWith("/api/state?device=")) {
            if (status == 404) return new MissingDevice(message);
            if (status == 409) return new IOException("设备暂时离线，正在等待重连");
        }
        return new IOException(message);
    }

    private JSONObject request(String method, String path, JSONObject body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + path).openConnection();
        try {
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(body != null && "zones".equals(body.optString("op")) ? 45000 : 15000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod(method);
            connection.setRequestProperty("Authorization", "Bearer " + key);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(data.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(data); }
            }
            int status = connection.getResponseCode();
            if (status == 401) throw new IOException("播放器账号登录已失效，请重新登录");
            if (status != 200) {
                String message = status == 409 ? "播放状态已变化，请刷新后重试" : "后台请求失败（HTTP " + status + "）";
                try (InputStream in = connection.getErrorStream()) {
                    if (in != null) message = new JSONObject(TidalClient.readText(in, 4096)).optString("error", message);
                } catch (Exception ignored) {}
                throw requestFailure(path, status, message);
            }
            try (InputStream in = connection.getInputStream()) {
                return new JSONObject(TidalClient.readText(in, 1024 * 1024));
            }
        } finally {
            connection.disconnect();
        }
    }
}
