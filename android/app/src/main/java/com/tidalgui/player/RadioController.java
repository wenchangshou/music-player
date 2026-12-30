package com.tidalgui.player;

import android.os.Handler;

import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

/** Main-thread owner of local radio playback. Network replies never take over a newer queue or account. */
@UnstableApi
final class RadioController {
    private final PlaybackService service;
    private final Handler main;
    private final ExecutorService network;
    private RadioSession session;
    private String credential, lastPlay;
    private int request;
    private long resetVersion = -1;
    private String homeUser = "";
    private boolean blockDj;
    private boolean pending;
    private int loadingMode;
    private boolean soundSupported, dnaSupported;
    private String loadingDnaKey = "";
    private long loadingSoundSeed;
    long revision;
    String status = "";

    RadioController(PlaybackService service, Handler main, ExecutorService network) {
        this.service = service;
        this.main = main;
        this.network = network;
    }

    private static long now() { return System.currentTimeMillis() / 1000L; }
    boolean active() { return session != null; }
    boolean loading() { return pending; }
    boolean blocksDj() { return blockDj || pending || active(); }
    int mode() { return pending ? loadingMode : session.mode; }

    boolean soundStation() {
        return pending ? loadingSoundSeed < 0 : active() && session.soundSeedId < 0;
    }

    boolean dnaStation() {
        return pending ? !loadingDnaKey.isEmpty() : active() && !session.dnaKey.isEmpty();
    }

    private boolean current(String user) {
        return user.equals(CloudPersonal.account(service)) && credential.equals(MediaServerClient.token(service));
    }

    void acceptHome(String user, CloudPersonal.Home home) {
        soundSupported = home.sound != null;
        dnaSupported = home.dnaSupported;
        if (!homeUser.equals(user)) {
            homeUser = user;
            resetVersion = -1;
        }
        if (home.learningResetVersion >= 0 && home.learningResetVersion > resetVersion) {
            if (resetVersion >= 0) clearHints(user);
            resetVersion = home.learningResetVersion;
        }
        tuning(user, home.tuning);
    }

    void clearHints(String user) {
        if (!active() || !user.equals(session.user)) return;
        session.clearHints();
        lastPlay = null;
        // A reply computed using forgotten history must not pre-empt the fresh session.
        if (pending) {
            request++;
            pending = false;
            notifyUI();
        }
    }

    void tuning(String user, RecommendationTuning tuning) {
        if (!active() || tuning == null || !user.equals(session.user)) return;
        if (tuning.paused(now()) && tuning.pauseUntil != session.pauseUntil) clearHints(user);
        session.pauseUntil = tuning.pauseUntil;
    }

    void start(String user, int mode, long pauseUntil) {
        start(user, mode, pauseUntil, 0);
    }

    void start(String user, int mode, long pauseUntil, long soundSeed) {
        start(user, mode, pauseUntil, soundSeed, "");
    }

    void start(String user, int mode, long pauseUntil, long soundSeed, String dnaKey) {
        if (!dnaKey.isEmpty() && (!user.equals(homeUser) || !dnaSupported || mode != 0)) return;
        if (pending || user.isEmpty() || !user.equals(CloudPersonal.account(service))) return;
        if (active() && !current(session.user)) detach();
        if (!active()) credential = MediaServerClient.token(service);
        RadioSession station = active() ? session : new RadioSession(user, mode, pauseUntil);
        load(station, mode, "", true, soundSeed, dnaKey);
    }

    void retry(String user, long pauseUntil) {
        if (!user.equals(homeUser) || !current(user)) return;
        start(user, loadingMode, pauseUntil, loadingSoundSeed, loadingDnaKey);
    }

    void steer(String direction) {
        if (active() && !pending && current(session.user)) load(session, session.mode, direction, true);
    }

    private void load(RadioSession station, int mode, String steer, boolean replace) {
        load(station, mode, steer, replace, station.soundSeedId, station.dnaKey);
    }

    private void load(RadioSession station, int mode, String steer, boolean replace, long soundSeed, String dnaKey) {
        boolean starting = !active();
        TidalClient.Track seed = service.current();
        long revisionBefore = service.queueRevision;
        int at = service.index;
        boolean sounds = soundSupported && station.user.equals(homeUser);
        String group = dnaSupported && station.user.equals(homeUser) && mode == 0 ? dnaKey : "";
        long soundId = group.isEmpty() && sounds && mode == 0 && soundSeed < 0 ? soundSeed : 0;
        long currentId = CloudPersonal.cloudTrack(seed) ? seed.id : 0;
        long anchor = starting ? (soundId < 0 ? soundId : currentId) : station.transitionId(service.queue, at, replace);
        JSONObject query;
        try {
            query = station.request(mode, steer, currentId, service.quality == 0 || service.quality == 3,
                    service.queue, at, now(), soundId, sounds ? anchor : 0, group);
        } catch (Exception invalid) { return; }
        int ticket = ++request;
        loadingMode = mode;
        loadingSoundSeed = soundId;
        loadingDnaKey = group;
        pending = true;
        status = "";
        notifyUI();
        ServerProfiles.Profile owner = ServerProfiles.current();
        String token = credential;
        network.execute(owner.wrap(() -> {
            JSONObject result = null;
            try {
                if (owner.active() && token.equals(MediaServerClient.token(service)))
                    result = CloudPersonal.request(service, station.user, query);
            } catch (Exception ignored) { /* Keep the queue intact and allow an explicit retry. */ }
            JSONObject response = result;
            main.post(() -> {
                if (request != ticket) return;
                pending = false;
                if (!owner.active() || !current(station.user)) { detach(); return; }
                if (revisionBefore != service.queueRevision || (starting && at != service.index)) {
                    if (replace) say("队列已变化，已保留你的新选择");
                    notifyUI();
                    tick();
                    return;
                }
                List<RadioSession.Song> batch = null;
                try {
                    if (response != null) batch = RadioSession.batch(response, mode, service.queue,
                            owner.media.feedback, now());
                } catch (Exception ignored) { }
                if (batch == null || batch.isEmpty()) {
                    station.exhausted = true;
                    status = batch == null ? "暂时无法续播，请重试" : "这批歌听完了，试试换台";
                    if (starting && batch == null) status = "暂时无法开启电台，请重试";
                    say(status);
                    notifyUI();
                    return;
                }
                station.mode = mode;
                station.soundSeedId = soundId;
                station.dnaKey = group;
                station.exhausted = false;
                status = "";
                if (starting) {
                    List<TidalClient.Track> queue = new ArrayList<>(service.queue.subList(at + 1, service.queue.size()));
                    station.append(queue, batch, true);
                    service.beginRadio(queue, station);
                } else {
                    if (replace) station.prune(service.queue, service.index);
                    boolean waiting = service.index == service.queue.size() - 1 && service.player.getPlayWhenReady()
                            && service.player.getPlaybackState() == Player.STATE_ENDED;
                    station.append(service.queue, batch, false);
                    revision++;
                    service.radioQueueChanged(waiting);
                    if (replace) say("已更新后续曲目，保留手动加入的歌");
                }
            });
        }));
    }

    void attach(RadioSession station) {
        session = station;
        credential = MediaServerClient.token(service);
        revision++;
    }

    void detach() {
        request++;
        session = null;
        loadingSoundSeed = 0;
        loadingDnaKey = "";
        pending = false;
        blockDj = false;
        lastPlay = null;
        status = "";
        revision++;
    }

    /** Stop only the radio's tail. Keep the current song, its work and all manual choices. */
    void stop() {
        boolean stopped = active() || pending;
        int before = service.queue.size();
        if (active()) session.prune(service.queue, service.index);
        detach();
        blockDj = stopped;
        if (before != service.queue.size()) service.radioQueueChanged(false);
        else notifyUI();
    }

    void cancelIfRunning() {
        if (active() || pending) stop();
    }

    /** A deliberate queue edit can take over playback without dropping any songs. */
    void yieldToQueue() {
        if (!active() && !pending) return;
        detach();
        blockDj = true;
        notifyUI();
    }

    void enableDj() { blockDj = false; }

    void tick() {
        if (!active()) return;
        if (!current(session.user)) { stop(); return; }
        if (pending || service.index < 0 || service.index >= service.queue.size()) return;
        if (session.consecutiveSkips >= 2) {
            session.consecutiveSkips = 0;
            if (!session.paused(now())) {
                load(session, session.mode, "switch", true);
                return;
            }
        }
        if (!session.exhausted && service.queue.size() - service.index - 1 <= RadioSession.REMAINING
                && (service.intendedPlay || service.isPlaying())) load(session, session.mode, "", false);
    }

    int nextManualSlot() {
        return active() ? session.afterWork(service.queue, service.index) : service.index + 1;
    }

    List<TidalClient.Track> manual(List<TidalClient.Track> items) {
        return active() ? session.manual(items) : items;
    }

    RadioSession.Song song() {
        return active() && current(session.user) ? session.lookup(service.current()) : null;
    }

    CloudPersonal.Origin origin(String user, TidalClient.Track song) {
        if (!active() || !session.user.equals(user) || !current(user)) return null;
        RadioSession.Song entry = session.lookup(song);
        return entry == null ? null : entry.origin;
    }

    void played(CloudPersonal.Play play) {
        if (!active() || !session.user.equals(play.user)) return;
        lastPlay = play.playId;
        session.played(play.id, "replay".equals(play.intent), play.at);
    }

    void left(CloudPersonal.Play play, long elapsed, long durationSeconds) {
        if (!active() || play == null || !play.playId.equals(lastPlay)) return;
        lastPlay = null;
        session.left(play.id, quickSkip(play, elapsed, durationSeconds), play.at);
    }

    static boolean quickSkip(CloudPersonal.Play play, long elapsed, long durationSeconds) {
        return play.skipped && !play.ended && elapsed > 0 && (elapsed < 3000L ||
                (elapsed < 30000L && (durationSeconds <= 0 || elapsed < durationSeconds * 500L)));
    }

    static void heartConfirmed(String user, long id, boolean liked) {
        PlaybackService player = PlaybackService.activeInstance;
        ServerProfiles.Profile owner = ServerProfiles.current();
        if (player == null) return;
        RadioController radio = player.radio;
        radio.main.post(() -> {
            if (owner.active() && radio.active() && user.equals(radio.session.user) && radio.current(user)
                    && radio.session.hasHeard(id)) radio.session.boost(id, liked, now());
        });
    }

    private void notifyUI() {
        revision++;
        if (service.listener != null) service.listener.run();
    }

    private void say(String message) {
        if (service.notice != null) service.notice.accept(message);
    }
}
