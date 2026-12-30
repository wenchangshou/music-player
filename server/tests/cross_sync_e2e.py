"""Run the cross-server regression with an existing listening-room binary.

    python3 server/tests/cross_sync_e2e.py server/target/debug/listening-room \
        [--legacy /path/to/0.8.6-binary] [--legacy087 /path/to/0.8.7-binary] \
        [--legacy088 /path/to/0.8.8-binary] [--legacy089 /path/to/0.8.9-binary] \
        [--legacy0810 /path/to/0.8.10-binary]

Only Python's standard library is required. Both servers use temporary databases,
synthetic track metadata, loopback HTTP, independent cookies and different passwords.
"""

import argparse
import hashlib
import http.client
import json
import os
import socket
import sqlite3
import subprocess
import tempfile
import time
from contextlib import closing
from pathlib import Path


SYNC = "/account/personal-sync"
USER = "cross_test"
BULK = 135  # Exercise the 128-entry page boundary.
MIX_A = dict(familiar=40, rediscover=30, explore=30, taste="longTerm", fatigue="strong")
MIX_B = dict(familiar=50, rediscover=25, explore=25, taste="recent", fatigue="gentle")
TRACKS = {
    "studio": ("Blue Horizon", "Original"),
    "hires": ("Blue Horizon", "Studio Deluxe"),
    "remaster": ("Blue Horizon (2024 Remaster)", "Reissue"),
    "other": ("North Wind", "Winter"),
    "extra": ("Harbor", "Spring"),
    "later": ("After Rain", "Only on Home"),
    "decoy": ("After Rain (Live)", "Concert"),
}
# Identical negative IDs deliberately refer to different recordings on each server.
CLOUD = dict(zip(TRACKS, [-101, -102, -103, -104, -105, -106, -107]))
HOME = dict(zip(TRACKS, [-104, -203, -201, -101, -102, -107, -106]))


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_for(predicate, description):
    deadline = time.monotonic() + 30
    while not predicate():
        if time.monotonic() >= deadline:
            raise AssertionError(description)
        time.sleep(0.25)


class Room:
    def __init__(self, binary, root, name, ids, cloud=None):
        self.binary = binary
        self.directory = root / name
        self.directory.mkdir()
        self.db = self.directory / "web_player.sqlite3"
        self.name, self.ids = name, ids
        self.port = port()
        while cloud and self.port == cloud.port:
            self.port = port()
        self.origin = f"http://127.0.0.1:{self.port}"
        self.cloud = cloud.origin if cloud else self.origin
        self.password = f"Fixture-{name}-9321"
        self.process = None
        self.cookie = ""

    def start(self, *, setup=False):
        assert self.process is None
        env = dict(PATH=os.environ["PATH"], HOME=str(self.directory), DEFAULT_WEBDAV_URL="",
                   LR_PERSONAL_SYNC_ORIGIN=self.cloud, NO_PROXY="127.0.0.1,localhost",
                   http_proxy="http://127.0.0.1:1", https_proxy="http://127.0.0.1:1")
        with (self.directory / "process.log").open("ab") as log:
            self.process = subprocess.Popen(
                [self.binary, "--host", "127.0.0.1", "--port", str(self.port),
                 "--data-dir", ".", "--assets", "web", "--admin-assets", "admin",
                 "--seed-json", "no-seed.json", "--origin", self.origin],
                cwd=self.directory, env=env, stdout=log, stderr=subprocess.STDOUT,
            )
        self.cookie = ""
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                raise AssertionError(f"{self.name} exited with {self.process.returncode}")
            try:
                if self.http("/health")["ok"]:
                    break
            except OSError:
                time.sleep(0.1)
        else:
            raise AssertionError(f"{self.name} startup timeout")
        self.http(SYNC, dict(action="status"), expected=(401, 403))
        self.http("/account/setup" if setup else "/account/login",
                  dict(username=USER, password=self.password, name=self.name))
        assert self.cookie

    def stop(self):
        if self.process is not None:
            self.process.terminate()
            try:
                self.process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
            self.process = None

    def http(self, path, payload=None, expected=(200,)):
        headers = {"Content-Type": "application/json"}
        if self.cookie:
            headers["Cookie"] = self.cookie
        with closing(http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)) as conn:
            if payload is None:
                conn.request("GET", path, headers=headers)
            else:
                conn.request("POST", path, json.dumps(payload), headers)
            r = conn.getresponse()
            body = r.read()
            assert r.status in expected, (self.name, path, (payload or {}).get("action"), r.status)
            if path in ("/account/login", "/account/setup"):
                self.cookie = r.getheader("Set-Cookie", "").split(";")[0]
            if path == SYNC and r.status == 200:
                assert "no-store" in r.getheader("Cache-Control", "")
            return json.loads(body)

    def initialize(self, *, bulk=True):
        self.start(setup=True)
        self.stop()
        music = self.directory / "music"
        music.mkdir()
        with closing(sqlite3.connect(self.db)) as db, db:
            db.execute("INSERT INTO sources(id,name,kind,config_json) VALUES('test','Test','local',?)",
                       (json.dumps({"path": str(music)}),))
        self.seed([key for key in TRACKS if self.ids is HOME or key != "later"], bulk=bulk)
        self.start()

    def seed(self, keys, *, bulk=True):
        assert self.process is None
        with closing(sqlite3.connect(self.db)) as db, db:
            for key in keys:
                tid = self.ids[key]
                title, album = TRACKS[key]
                meta = dict(title=title, album=album, artist="Sample Artist", duration=180,
                            bitDepth=24 if key == "hires" else 16, sampleRate=44100, lossless=True)
                if key == "later":
                    meta.update(genre="Jazz", year="1996", language="yue")
                db.execute(
                    "INSERT INTO source_tracks(id,source_id,rel_path,file_name,meta_json,tags_enriched,ord)"
                    " VALUES(?,'test',?,'sample.wav',?,1,?)",
                    (tid, key + ".wav", json.dumps(meta), -tid),
                )
            db.execute("UPDATE sources SET track_count=(SELECT count(*) FROM source_tracks)")
            if bulk and self.ids is CLOUD and "extra" in keys:
                db.executemany(
                    "INSERT INTO play_events(username,track_id,played_at,played_ms,play_id,device)"
                    " VALUES(?,?,?,32000,?,'desktop')",
                    ((USER, self.ids["extra"], int(time.time()) - 10000 - i, f"bulk-{i}") for i in range(BULK)),
                )

    def account(self, action="status", **fields):
        # The Home scheduler can be exchanging the same account when the
        # foreground client requests an immediate update.
        deadline = time.monotonic() + 5
        while True:
            result = self.http(SYNC, dict(action=action, **fields), expected=(200, 409))
            if result.get("ok") and "linked" in result:
                return result
            if action not in ("sync", "unlink") or time.monotonic() > deadline:
                raise AssertionError((self.name, action, result.get("error")))
            time.sleep(0.1)

    def library(self, action="personal-home", **fields):
        return self.http("/api/control", dict(op="library", action=action, **fields))

    def favorite(self, key, value=True):
        self.library("personal-preference", id=self.ids[key], favorite=value)

    def favorites(self):
        return set(self.library()["favoriteIds"])

    def version(self, key):
        self.library("preferred-version", id=self.ids[key], preferred=True)

    def preferred(self):
        return self.library("track-versions", id=self.ids["studio"])["preferredId"]

    def tune(self, **fields):
        version = self.library()["tuning"]["version"]
        return self.library("personal-tuning", expectedVersion=version, **fields)["tuning"]

    def check_mix(self, mix):
        remote = self.http("/api/control", dict(op="profile-sync"))["tuning"]
        assert {k: remote[k] for k in mix} == mix
        assert self.library()["tuning"] == remote

    def play(self, key, play_id, ms=50000, *, at=None, intent="manual", **feedback):
        result = self.http("/api/control", dict(
            op="listening-stats", action="record", trackId=self.ids[key],
            device=self.name, playId=play_id, playedAt=at or int(time.time()),
            playedMs=ms, intent=intent, **feedback,
        ))
        assert result["recorded"]

    def events(self):
        with closing(sqlite3.connect(self.db.as_uri() + "?mode=ro", uri=True)) as db:
            rows = db.execute("SELECT play_id,track_id,played_ms,intent FROM play_events WHERE username=?", (USER,)).fetchall()
        events = {play: (tid, ms, intent) for play, tid, ms, intent in rows}
        assert len(events) == len(rows), "duplicate play"
        return events

    def profile(self, **fields):
        return self.library("personal-profile", **fields)["profile"]

    def deep(self, offset, **fields):
        result = self.library("personal-profile", utcOffset=offset, **fields)
        assert result["deepSupported"]
        return result["deep"]

    def deep_rows(self):
        with closing(sqlite3.connect(self.db.as_uri() + "?mode=ro", uri=True)) as db:
            return db.execute(
                "SELECT subject,value,updated_at FROM user_learning WHERE username=? AND subject GLOB 'deep:*'"
                " ORDER BY subject", (USER,),
            ).fetchall()

    def radio(self, mode=None):
        current = self.library()["radio"]
        if mode is None:
            return current
        saved = self.library("personal-radio", edit="default", mode=mode, expectedVersion=current["version"])
        assert saved["radio"]["mode"] == mode and saved["radio"] == self.library()["radio"]
        return saved["radio"]

    def evidence(self, play_id):
        with closing(sqlite3.connect(self.db.as_uri() + "?mode=ro", uri=True)) as db:
            return db.execute(
                "SELECT end_reason,rec_section,rec_bucket,rec_batch,learn_meta FROM play_events"
                " WHERE username=? AND play_id=?", (USER, play_id),
            ).fetchone()


def exercise(home, cloud):
    home.initialize()
    cloud.initialize()
    home.favorite("studio")
    home.favorite("later")
    home.play("studio", "home-first")
    home.play("other", "same-session", 12000)
    home.play("later", "pending")
    cloud.favorite("other")
    cloud.play("other", "cloud-first")
    cloud.play("other", "same-session", 42000)
    cloud.version("hires")
    cloud.tune(tuning=MIX_A)
    for room in (home, cloud):
        assert not room.account()["linked"]
    assert home.favorites() == {HOME["studio"], HOME["later"]}
    assert cloud.favorites() == {CLOUD["other"]}
    assert home.preferred() == 0 and home.library()["tuning"]["version"] == 0
    assert "home-first" not in cloud.events() and "cloud-first" not in home.events()
    print("PASS same username alone never authorizes a merge", flush=True)

    home.http(SYNC, dict(action="status", expectedUsername="someone_else"), expected=(409,))
    invite = cloud.account("issue")
    code = invite["code"]
    assert len(code) == 12
    assert time.time() < invite["expiresAt"] <= time.time() + 600
    other = dict(username="another_user", password="anotherFixture2026")
    home.http("/api/control", dict(op="web-users", action="create", permissions={"allowCloudLibrary": True}, **other))
    original = home.cookie
    home.http("/account/login", other)
    assert home.account()["username"] == other["username"]
    home.http(SYNC, dict(action="link", code=code), expected=(400, 403))
    assert not home.account()["linked"] and not cloud.account()["linked"]
    home.cookie = original
    print("PASS stale client session and different username rejected", flush=True)
    home.account("link", code=code)
    for _ in range(3):
        home.account("sync")
    for room in (home, cloud):
        status = room.account()
        assert status["role"] == room.name and status["linked"] and status["lastSync"] > 0
        assert not {"code", "secret", "token", "password"} & status.keys()
        events = room.events()
        assert len(events) == BULK + (4 if room is home else 3)
        assert events["home-first"][0] == room.ids["studio"]
        assert events["cloud-first"][0] == room.ids["other"]
        assert events["same-session"][:2] == (room.ids["other"], 42000)
        assert events[f"bulk-{BULK - 1}"][0] == room.ids["extra"]
        assert room.preferred() == room.ids["hires"]
        room.check_mix(MIX_A)
    assert cloud.account()["pending"] > 0
    assert cloud.favorites() == {CLOUD["studio"], CLOUD["other"]}
    assert home.favorites() == {HOME[k] for k in ("studio", "other", "later")}
    print("PASS paginated merge, independent IDs, deduplication, likes, version, tuning and pending tracks", flush=True)

    cloud.stop()
    home.favorite("other", False)
    home.favorite("extra")
    home.version("remaster")
    home.tune(tuning=MIX_B)
    home.play("extra", "offline")
    home.http(SYNC, dict(action="sync"), expected=(200, 502, 503, 504))
    assert home.account()["linked"] and home.account()["error"]
    home.stop()
    cloud.seed(["later"])
    cloud.start()
    cloud.favorite("studio", False)
    cloud.play("hires", "cloud-offline")
    # A pause increments the local revision, but must not overwrite the
    # independent mix edit that Home made while the peers were disconnected.
    paused_until = cloud.tune(pauseLearning=True)["pauseUntil"]
    home.start()
    wait_for(lambda: "offline" in cloud.events() and "cloud-offline" in home.events(), "automatic catch-up")
    for _ in range(2):
        home.account("sync")
    for room in (home, cloud):
        status = room.account()
        assert not status["pending"] and not status["error"]
        assert room.favorites() == {room.ids["later"], room.ids["extra"]}
        assert room.preferred() == room.ids["remaster"]
        events = room.events()
        assert len(events) == BULK + 6
        assert events["pending"][0] == room.ids["later"]
        assert events["offline"][0] == room.ids["extra"]
        assert events["cloud-offline"][0] == room.ids["hires"]
        assert room.library()["tuning"]["pauseUntil"] == paused_until
        room.check_mix(MIX_B)
    home.tune(pauseLearning=False)
    home.account("sync")
    assert cloud.library()["tuning"]["pauseUntil"] == 0
    print("PASS outage, restart, unlike, version replacement, later catalog match and independent pause/mix edits", flush=True)

    cloud.version("studio")
    cloud.tune(tuning=MIX_A)
    until = cloud.tune(pauseLearning=True)["pauseUntil"]
    home.account("sync")
    assert home.preferred() == HOME["studio"]
    assert home.library()["tuning"]["pauseUntil"] == until > time.time()
    home.check_mix(MIX_A)
    home.play("studio", "private")
    home.account("sync")
    assert cloud.events()["private"][2] == "paused"
    home.tune(pauseLearning=False)
    home.account("sync")
    assert cloud.library()["tuning"]["pauseUntil"] == 0
    print("PASS reverse preference updates and paused learning", flush=True)

    # Pre-session clients had no play ID. Once imported, its generated ID must
    # still identify the original row when a new link seeds the other peer.
    home.play("extra", "", ms=37000)
    home.account("sync")
    for room in (home, cloud):
        assert sum(ms == 37000 for _, ms, _ in room.events().values()) == 1
    home.account("unlink")
    assert not home.account()["linked"]
    wait_for(lambda: not cloud.account()["linked"], "Home revocation")
    home.http(SYNC, dict(action="link", code=code), expected=(400,))
    assert not home.account()["linked"]
    home.favorite("studio")
    home.play("studio", "unlinked")
    assert CLOUD["studio"] not in cloud.favorites() and "unlinked" not in cloud.events()
    assert "private" in home.events() and "private" in cloud.events()
    print("PASS revoke, one-time code, isolated later edits and retained merged history", flush=True)

    home.account("link", code=cloud.account("issue")["code"])
    home.account("sync")
    for room in (home, cloud):
        events = room.events()
        assert sum(ms == 37000 for _, ms, _ in events.values()) == 1, "legacy playback duplicated on relink"
        assert len(events) == BULK + 9
    cloud.account("unlink")
    home.http(SYNC, dict(action="sync"), expected=(400, 409))
    assert not home.account()["linked"]
    print("PASS relink without duplicating legacy plays and Cloud revocation", flush=True)

    # Local track IDs are path-derived. Simulate a file being replaced in
    # place between listening and pairing. The play belongs to the old song.
    home.play("studio", "before-replacement")
    home.stop()
    with closing(sqlite3.connect(home.db)) as db, db:
        db.execute(
            "UPDATE source_tracks SET meta_json=(SELECT meta_json FROM source_tracks WHERE id=?) WHERE id=?",
            (HOME["other"], HOME["studio"]),
        )
    home.start()
    home.account("link", code=cloud.account("issue")["code"])
    home.account("sync")
    assert cloud.events()["before-replacement"][0] == CLOUD["studio"], "reused local ID relabeled an old play"
    print("PASS historical metadata survives an in-place file replacement", flush=True)


RECOMMENDED = dict(recSection="mix", recBucket="explore", recBatch="e2e-217", utcOffset=480)
MUTE = dict(dimension="artists", name="Sample Artist")


def drain(home):
    for _ in range(3):
        assert not home.account("sync")["error"]


def matching_profiles(home, cloud):
    left, right = home.profile(), cloud.profile()
    # Playable IDs and the local time-of-day heading can intentionally differ.
    for key in ("windows", "hours", "stats", "muted"):
        assert left[key] == right[key], (key, left[key], right[key])
    return left


def exercise_learning(home, cloud):
    home.initialize(bulk=False)
    cloud.initialize(bulk=False)
    now = int(time.time())
    # The discovery is missing on Cloud. Its artist, language, decade, like
    # and subsequent manual return must all count before the file arrives.
    home.play("later", "first", 180000, at=now-9*86400, ended=True, **RECOMMENDED)
    home.play("later", "return", at=now-6*86400, intent="search")
    home.favorite("later")
    seen = home.library("personal-seen", ids=[HOME["later"]], section="mix", batchId="e2e-217")
    assert seen["recorded"] == 1
    home.tune(tuning=dict(MIX_B, smartMix=True))
    cloud.play("other", "skipped", 450, endReason="skip", **RECOMMENDED)
    cloud.profile(edit="mute", **MUTE)
    assert home.profile()["muted"] == [] and cloud.profile()["stats"]["seen"] == 0
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert cloud.account()["pending"] > 0 and "first" not in cloud.events()
    snapshot = matching_profiles(home, cloud)
    assert snapshot["muted"] == [MUTE]
    assert snapshot["stats"]["seen"] == 1 and snapshot["stats"]["recommended"] == 2
    assert snapshot["stats"]["replayed"] == snapshot["stats"]["liked"] == 1
    assert snapshot["windows"]["lifetime"]["plays"] == 2
    assert snapshot["windows"]["week"]["languages"][0]["name"] == "粤语"
    assert home.evidence("skipped") == cloud.evidence("skipped")
    assert home.evidence("skipped")[:4] == ("skip", "mix", "explore", "e2e-217")
    cloud.check_mix(dict(MIX_B, smartMix=True))
    print("PASS profile, impressions, sub-3s skip, seven-day return, missing-track likes and smart mix", flush=True)

    # Independent, concurrent edits while disconnected. A future library
    # match replaces the pending metadata without counting the track twice.
    cloud.stop()
    home.profile(edit="unmute", **MUTE)
    home.tune(tuning=dict(MIX_B, smartMix=False))
    home.stop()
    cloud.seed(["later"])
    cloud.start()
    cloud.tune(tuning=MIX_A)
    cloud.play("studio", "cloud-choice", at=now-60, **RECOMMENDED)
    home.start()
    drain(home)
    assert not cloud.account()["pending"]
    assert home.evidence("first") == cloud.evidence("first")
    match = matching_profiles(home, cloud)
    assert not match["muted"] and match["windows"]["lifetime"]["plays"] == 3
    for room in (home, cloud):
        room.check_mix(dict(MIX_A, smartMix=False))
    print("PASS offline correction, pending promotion without duplicate votes, parallel switch and ratio changes", flush=True)

    cloud.profile(edit="clearWeek")
    drain(home)
    assert matching_profiles(home, cloud)["windows"]["lifetime"]["plays"] == 1
    home.play("hires", "late-checkpoint", at=now-200)
    drain(home)
    assert matching_profiles(home, cloud)["windows"]["lifetime"]["plays"] == 1
    home.account("unlink")
    home.profile(edit="reset")
    assert not home.profile()["windows"]["lifetime"]["plays"]
    assert cloud.profile()["windows"]["lifetime"]["plays"] == 1
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert not matching_profiles(home, cloud)["windows"]["lifetime"]["plays"]
    assert len(home.events()) == len(cloud.events()) == 5
    print("PASS clear week, delayed checkpoints, reset across relink and history preservation", flush=True)


def exercise_rollout(home, cloud, upgrade):
    for room in (home, cloud):
        room.initialize(bulk=False)
    new = home if upgrade is cloud else cloud
    new.play("studio", "new-client", 420, endReason="skip", **RECOMMENDED)
    new.play("hires", "offset", utcOffset=0)
    new.tune(tuning=dict(MIX_B, smartMix=True))
    new.profile(edit="mute", **MUTE)
    # This stays unresolved in Cloud until both servers have upgraded.
    home.play("later", "pending-legacy", 61000)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    upgrade.check_mix(MIX_B)
    upgrade.tune(tuning=MIX_A)
    drain(home)
    new.check_mix(dict(MIX_A, smartMix=True))
    assert "pending-legacy" not in cloud.events()
    upgrade.stop()
    upgrade.binary = new.binary
    upgrade.start()
    drain(home)
    for room in (home, cloud):
        room.check_mix(dict(MIX_A, smartMix=True))
        assert room.evidence("new-client")[:4] == ("skip", "mix", "explore", "e2e-217")
        assert json.loads(room.evidence("offset")[4])["offset"] == 0
    snapshot = matching_profiles(home, cloud)
    assert snapshot["muted"] == [MUTE]
    assert snapshot["windows"]["week"]["languages"][0]["name"] == "粤语"
    assert snapshot["stats"]["recommended"] == 1
    assert snapshot["windows"]["lifetime"]["plays"] == 2
    print(f"PASS 0.8.6 {upgrade.name} upgrade, negotiated learning replay and preserved pending metadata", flush=True)


def exercise_existing_pair(home, cloud, binary):
    for room in (home, cloud):
        room.initialize(bulk=False)
    home.play("later", "unmatched-086")
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert cloud.account()["pending"] == 1
    for room in (cloud, home):
        room.stop()
        room.binary = binary
        room.start()
        drain(home)
    assert cloud.account()["pending"] == 1
    snapshot = matching_profiles(home, cloud)
    assert snapshot["windows"]["week"]["languages"][0]["name"] == "粤语"
    assert snapshot["windows"]["lifetime"]["plays"] == 1
    print("PASS existing 0.8.6 pair upgraded cloud-first, original unmatchable recording gained portable evidence", flush=True)


RADIO = dict(recSection="radio", recBucket="explore", recBatch="radio-218", utcOffset=480)


def exercise_radio(home, cloud):
    for room in (home, cloud):
        room.initialize(bulk=False)
        assert room.radio() == dict(mode="smart", version=0)
    home.radio("gems")
    cloud.favorite("other")
    # Elect a single immutable selection from a real server-produced batch.
    # Its recommendation identity must survive ID remapping and later skips.
    batch = cloud.library("personal-radio", mode="favorites")
    assert batch["mode"] == "favorites" and batch["radio"] == cloud.radio()
    pick = next(song for song in batch["tracks"] if song["id"] == CLOUD["other"])
    assert pick["reason"] and pick["recSection"] == "radio" and pick["recBatch"] == batch["batchId"]
    cloud.play("other", "radio-skip", 770, endReason="skip",
               **{k: pick[k] for k in ("recSection", "recBatch", "recBucket")})
    cloud.library("personal-seen", ids=[pick["id"]], section="radio", batchId=batch["batchId"])
    home.play("later", "radio-pending", **RADIO)
    home.library("personal-preference", id=HOME["extra"], similar=True)
    cloud.library("personal-preference", id=CLOUD["studio"], disliked=True)
    before = cloud.library()["personalRevision"]
    assert not home.account("link", code=cloud.account("issue")["code"])["error"]
    drain(home)
    assert cloud.library(ifRevision=before)["radio"] == home.radio()
    assert cloud.radio()["mode"] == "gems"
    for room in (home, cloud):
        assert room.library()["similarIds"] == [room.ids["extra"]]
        assert room.library()["dislikedIds"] == [room.ids["studio"]]
        assert room.evidence("radio-skip")[:4] == ("skip", "radio", pick["recBucket"], batch["batchId"])
    assert cloud.account()["pending"] == 1
    stats = matching_profiles(home, cloud)["stats"]
    assert stats["recommended"] == 2 and stats["seen"] == 1
    print("PASS actual radio batch, station preference, recommendation feedback, skip and unmatched learning", flush=True)

    # Home steers this listening session without persisting a new default.
    temp = home.library("personal-radio", mode="smart", steer="switch", recentIds=[HOME["other"]],
                        skipIds=[HOME["studio"]], boostIds=[HOME["extra"]])
    assert temp["mode"] == "smart" and temp["radio"]["mode"] == "gems"
    drain(home)
    assert cloud.radio() == home.radio() == temp["radio"]
    cloud.stop()
    home.tune(tuning=dict(MIX_B, smartMix=True))
    home.library("personal-preference", id=HOME["studio"], disliked=False)
    home.stop()
    cloud.seed(["later"])
    cloud.start()
    updated = cloud.radio("night")
    cloud.library("personal-preference", id=CLOUD["extra"], similar=False)
    home.start()
    drain(home)
    assert cloud.radio() == home.radio() == updated
    assert cloud.evidence("radio-pending") == home.evidence("radio-pending")
    assert not cloud.account()["pending"] and matching_profiles(home, cloud)["stats"] == stats
    for room in (home, cloud):
        room.check_mix(dict(MIX_B, smartMix=True))
        assert not room.library()["similarIds"] and not room.library()["dislikedIds"]
    home.http("/api/control", dict(op="library", action="personal-radio", edit="default", mode="classical",
                                   expectedVersion=temp["radio"]["version"]), expected=(409,))
    assert home.radio() == updated
    home.profile(edit="reset")
    drain(home)
    assert not matching_profiles(home, cloud)["stats"]["recommended"]
    assert home.radio() == cloud.radio() == updated
    assert len(home.events()) == len(cloud.events()) == 2
    print("PASS local-only session, concurrent radio/tuning updates, stale version rejection and reset", flush=True)


def exercise_radio_rollout(home, cloud, first, binary):
    # Both start on actual 0.8.7 releases, already linked and familiar with
    # the learning protocol. Each side must also tolerate the other updating first.
    for room in (home, cloud):
        room.initialize(bulk=False)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    second = cloud if first is home else home
    first.stop()
    first.binary = binary
    first.start()
    saved = first.radio("hifi")
    first.play("other", "mixed-radio", 810, endReason="skip", **RADIO)
    first.library("personal-seen", ids=[first.ids["other"]], section="radio", batchId=RADIO["recBatch"])
    first.favorite("studio")
    if first is home:
        home.play("later", "mixed-pending", **RADIO)
    second.profile(edit="mute", **MUTE)
    second.tune(tuning=dict(MIX_A, smartMix=True))
    drain(home)
    assert second.favorites() == {second.ids["studio"]}
    assert second.evidence("mixed-radio")[:4] == ("skip", "mix", "explore", RADIO["recBatch"])
    # A 0.8.7 peer still learns from the recording without the new source marker.
    assert matching_profiles(home, cloud)["stats"]["seen"] == 1
    first.check_mix(dict(MIX_A, smartMix=True))
    second.stop()
    second.binary = binary
    second.start()
    drain(home)
    assert home.radio() == cloud.radio() == saved
    for room in (home, cloud):
        assert room.evidence("mixed-radio")[:4] == ("skip", "radio", "explore", RADIO["recBatch"])
    if first is home:
        assert cloud.account()["pending"] == 1
        cloud.stop()
        cloud.seed(["later"])
        cloud.start()
        drain(home)
        assert home.evidence("mixed-pending") == cloud.evidence("mixed-pending")
        assert not cloud.account()["pending"]
    assert matching_profiles(home, cloud)["stats"]["recommended"] == (2 if first is home else 1)
    assert len(home.events()) == len(cloud.events()) == (2 if first is home else 1)
    reverse = second.radio("smart")
    drain(home)
    assert first.radio() == reverse
    print(f"PASS linked 0.8.7 pair upgraded {first.name}-first, exact radio source recovered without duplication",
          flush=True)


def morning_offset(now):
    # Put "now" at 10:00 in a valid client time zone. The two weekly
    # sessions then share a weekday/weekend slot and never straddle midnight.
    offset = 600 - now // 60 % 1440
    return offset if offset >= -720 else offset + 1440


def exercise_deep(home, cloud):
    for room in (home, cloud):
        room.initialize(bulk=False)
    now = int(time.time())
    offset = morning_offset(now)
    for room, weeks in [(home, 2), (cloud, 1)]:
        at = now - weeks * 7 * 86400 - 600
        room.play("other", f"source-{weeks}", 180000, at=at, intent="search", ended=True, utcOffset=offset)
        room.play("extra", f"follow-{weeks}", 180000, at=at+180, ended=True, utcOffset=offset)
        assert not room.deep(offset)["links"]
    # One pre-existing heart and one newly liked discovery whose file is
    # absent from Cloud. The two recommendations must not count as two wins.
    home.favorite("studio")
    home.stop()
    with closing(sqlite3.connect(home.db)) as db, db:
        db.execute("UPDATE user_favorites SET created_at=? WHERE username=?", (now-90*86400, USER))
    home.start()
    home.play("studio", "old-heart", 180000, at=now-3*86400, ended=True, **dict(RADIO, recBucket="familiar"))
    home.play("later", "new-heart", 180000, at=now-2*86400, ended=True, **RADIO)
    home.favorite("later")
    home.tune(tuning=MIX_A)
    cloud.deep(offset, edit="scene", enabled=True)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert cloud.account()["pending"] == 2
    assert matching_profiles(home, cloud)["stats"]["liked"] == 1
    first = home.deep(offset)
    trend = first["trends"]["current"]
    assert trend["total"] == trend["accepted"] == 2 and trend["fresh"] == trend["liked"] == 1
    assert first["scene"]["enabled"] and first["scene"]["days"] >= 2
    assert any("North Wind" in x["from"] and "Harbor" in x["to"] and x["days"] == 2 for x in first["links"])
    for name in ("scene", "links", "trends"):
        assert first[name] == cloud.deep(offset)[name], name
    for room in (home, cloud):
        room.check_mix(MIX_A)
    print("PASS combined two-day ordered association, client-local scene, adaptive fatigue and new likes only",
          flush=True)

    # Ignore a single play on the opposite server, then undo from its
    # origin. No play history or recommendation provenance may be deleted.
    correction = home.deep(offset, edit="deep", id=HOME["extra"], signal="ignorePlay")
    assert not correction["links"]
    undo = correction["feedback"][0]
    drain(home)
    assert not cloud.deep(offset)["links"]
    cloud.deep(offset, edit="undoDeep", key=undo["key"], version=undo["version"])
    drain(home)
    home.http("/api/control", dict(op="library", action="personal-profile", edit="undoDeep",
                                  key=undo["key"], version=undo["version"]), expected=(409,))
    for room in (home, cloud):
        assert room.deep(offset)["links"] == first["links"]
        assert "follow-1" in room.events()
    assert cloud.deep_rows() == home.deep_rows()
    print("PASS targeted learning correction on Home, undo on Cloud, relation restored without replaying history",
          flush=True)

    # Store edits on both hosts while disconnected. Match the missing track
    # on reconnect; both the prior feedback and the association must survive.
    cloud.stop()
    home.deep(offset, edit="deep", id=HOME["later"], signal="tired")
    home.deep(offset, edit="scene", enabled=False)
    home.stop()
    cloud.seed(["later"])
    cloud.start()
    cloud.deep(offset, edit="deep", id=CLOUD["other"], signal="lessArtist")
    cloud.tune(tuning=MIX_B)
    home.start()
    drain(home)
    assert home.deep_rows() == cloud.deep_rows()
    assert not cloud.account()["pending"]
    assert matching_profiles(home, cloud)["stats"]["liked"] == 1
    for room in (home, cloud):
        state = room.deep(offset)
        assert not state["scene"]["enabled"] and len(state["feedback"]) == 2
        assert state["trends"] == first["trends"] and state["links"] == first["links"]
        assert len(room.events()) == 6
        room.check_mix(MIX_B)
    print("PASS concurrent offline feedback, scene toggle, fatigue setting, pending discovery and trend convergence",
          flush=True)

    cloud.stop()
    home.deep(offset, edit="deep", id=HOME["extra"], signal="more")
    home.stop()
    cloud.start()
    cloud.deep(offset, edit="reset")
    home.start()
    drain(home)
    for room in (home, cloud):
        state = room.deep(offset)
        assert not state["scene"]["enabled"] and not state["feedback"] and not state["links"]
        assert len(room.events()) == 6
        room.check_mix(MIX_B)
    print("PASS delayed feedback cannot revive a reset profile, manual scene and fatigue settings retained", flush=True)


def exercise_pending_deep(home, cloud):
    for room in (home, cloud):
        room.initialize(bulk=False)
    now = int(time.time())
    offset = morning_offset(now)
    for week in (1, 2):
        at = now - week * 7 * 86400 - 600
        home.play("later", f"start-{week}", 180000, at=at, ended=True, utcOffset=offset)
        home.play("extra", f"end-{week}", 180000, at=at+180, ended=True, utcOffset=offset)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert cloud.account()["pending"] == 2 and len(cloud.deep(offset)["links"]) == 1
    # The receiver has no playable ID for the first half of each pair.
    # It must still honor matching exclusion flags before calculating links.
    for key, on, off in [("archiveOnly", True, False), ("disliked", True, False),
                         ("snoozeDays", 30, 0), ("artistMuted", True, False)]:
        for state, expected in [(on, 0), (off, 1)]:
            home.library("personal-preference", id=HOME["later"], **{key: state})
            drain(home)
            a, b = home.deep(offset), cloud.deep(offset)
            assert len(a["links"]) == expected and a["links"] == b["links"], (key, state, a, b)
            assert a["scene"] == b["scene"]
    print("PASS unmatched song associations honor archive, dislike, snooze, artist blocks and reversals", flush=True)


def exercise_pending_pause(home, cloud):
    for room in (home, cloud):
        room.initialize(bulk=False)
    now = int(time.time())
    offset = morning_offset(now)
    # A and C are playable on both hosts. B, between them, exists only on
    # Home. Test both explicit paused intent and a late pause interval twice.
    intervals = []
    for week in (1, 2, 3, 4):
        at = now - week * 7 * 86400 - 600
        home.play("other", f"before-{week}", 180000, at=at, ended=True, utcOffset=offset)
        home.play("later", f"private-{week}", 180000, at=at+180, ended=True, **RADIO)
        home.play("extra", f"after-{week}", 180000, at=at+360, ended=True, utcOffset=offset)
        if week > 2:
            intervals.append((USER, at+180, at+360))
    home.stop()
    with closing(sqlite3.connect(home.db)) as db, db:
        db.execute("UPDATE play_events SET intent='paused' WHERE play_id IN ('private-1','private-2')")
        db.executemany("INSERT INTO user_learning_pauses(username,started_at,until) VALUES(?,?,?)", intervals)
    home.start()
    home.account("link", code=cloud.account("issue")["code"])
    for missing in (True, False):
        if not missing:
            cloud.stop()
            cloud.seed(["later"])
            cloud.start()
        drain(home)
        assert cloud.account()["pending"] == (4 if missing else 0)
        data = matching_profiles(home, cloud)
        assert data["windows"]["lifetime"]["plays"] == 8 and not data["stats"]["recommended"]
        for room in (home, cloud):
            state = room.deep(offset)
            assert not state["links"] and not state["trends"]["current"]["total"]
    assert len(home.events()) == len(cloud.events()) == 12
    print("PASS paused unmatched songs interrupt associations before and after catalog matching", flush=True)


def exercise_deep_rollout(home, cloud, first, binary):
    for room in (home, cloud):
        room.initialize(bulk=False)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    second = cloud if first is home else home
    first.stop()
    first.binary = binary
    first.start()
    first.deep(480, edit="scene", enabled=False)
    saved = first.deep(480, edit="deep", id=first.ids["extra"], signal="tired")["feedback"][0]
    first.play("other", "still-radio", **RADIO)
    second.radio("gems")
    drain(home)
    assert first.radio() == second.radio()
    assert second.evidence("still-radio") == first.evidence("still-radio")
    assert first.deep_rows() and not second.deep_rows()
    first.deep(480, edit="undoDeep", key=saved["key"], version=saved["version"])
    first.deep(480, edit="deep", id=first.ids["other"], signal="sceneMore")
    second.tune(tuning=MIX_A)
    drain(home)
    first.check_mix(MIX_A)
    second.stop()
    second.binary = binary
    second.start()
    drain(home)
    assert first.deep_rows() == second.deep_rows()
    assert any(key == saved["key"] and value == "0" for key, value, _ in second.deep_rows())
    state = second.deep(480)
    assert not state["scene"]["enabled"] and len(state["feedback"]) == 1
    second.deep(480, edit="scene", enabled=True)
    drain(home)
    assert first.deep(480)["scene"]["enabled"]
    assert first.deep_rows() == second.deep_rows() and len(first.events()) == len(second.events()) == 1
    print(f"PASS linked 0.8.8 pair upgraded {first.name}-first, independent deep replay with cancellation "
          "and reverse scene change", flush=True)


def recording(key):
    title, album = TRACKS[key]
    tags = [title.lower(), "sample artist", album.lower(), 180, 0, 0, 44100, 24 if key == "hires" else 16,
            "", "", ""]
    return hashlib.sha256(json.dumps(tags, separators=(",", ":")).encode()).hexdigest()


def measure(room, key, *, bpm=120, bulk=False, local=True):
    # Fixture rows exercise the same permanent SQL revision triggers as the
    # analyzer. No audio, directory scan, or playback engine is necessary.
    value = json.dumps(dict(v=1, bpm=bpm, energy=65, brightness=42, bass=64, dynamics=55, pulse=63, shape=45),
                       separators=(",", ":"))
    save_measurements(room, key, "sound_features", value, bulk, local)


def measure_dna(room, key, *, warmth=65, bulk=False, local=True):
    value = json.dumps(dict(v=1, warmth=warmth, clarity=42, texture=56, attack=55, variation=63,
                            vocals=0, instrument=0, mood=0), separators=(",", ":"))
    save_measurements(room, key, "dna_features", value, bulk, local)


def save_measurements(room, key, table, value, bulk, local):
    assert table in ("sound_features", "dna_features")
    keys = [recording(key)]
    if bulk:
        base = 2000 if room.ids is HOME else 1000
        keys.extend(f"{base+i:064x}" for i in range(BULK))
    with closing(sqlite3.connect(room.db)) as db, db:
        db.executemany(
            f"INSERT INTO {table}(recording,value,updated_at,local) VALUES(?,?,?,?)"
            " ON CONFLICT(recording) DO UPDATE SET local=excluded.local,value=excluded.value,updated_at=excluded.updated_at",
            [(k, value, int(time.time()*1000), local) for k in keys],
        )


def feature_cache(room, *, dna=False):
    table, field = ("dna_features", "warmth") if dna else ("sound_features", "bpm")
    with closing(sqlite3.connect(room.db.as_uri() + "?mode=ro", uri=True)) as db:
        return {key: (json.loads(v)[field], local) for key, v, local in db.execute(
            f"SELECT recording,value,local FROM {table}"
        )}


def sound_rows(room):
    return learning_rows(room, "sound")


def learning_rows(room, prefix):
    with closing(sqlite3.connect(room.db.as_uri() + "?mode=ro", uri=True)) as db:
        return {k: (v, stamp) for k, v, stamp in db.execute(
            "SELECT subject,value,updated_at FROM user_learning WHERE username=? AND subject GLOB ?",
            (USER, prefix + ":*"),
        )}


def sound(room, **fields):
    result = room.library("personal-profile", utcOffset=480, **fields)
    assert result["soundSupported"]
    return result["sound"]


def exercise_sound(home, cloud):
    for room in (home, cloud):
        room.initialize(bulk=False)
    measure(home, "later", bpm=90, bulk=True)
    measure(home, "other", bpm=70)
    measure(cloud, "extra", bpm=145, bulk=True)
    assert sound(home)["analyzed"] == 2 and sound(cloud)["analyzed"] == 1
    now = int(time.time())
    for i in range(6):
        room = home if i % 2 else cloud
        room.play("later" if room is home else "extra", f"sound-{i}", 180000, ended=True,
                  at=now-86400*(i+1), utcOffset=480)
    saved = sound(home, edit="sound", id=HOME["later"], signal="tempo")["feedback"][0]
    sound(cloud, edit="transition", mode="rise")
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert cloud.account()["pending"] == 3
    assert sound_rows(home) == sound_rows(cloud)
    left, right = sound(home), sound(cloud)
    assert left["transition"] == right["transition"] == "rise"
    assert left["feedback"] == right["feedback"] and saved["key"] == right["feedback"][0]["key"]
    assert left["profiles"] == right["profiles"] and any(p["tags"] for p in right["profiles"]), (left, right)
    assert left["analyzed"] == 3 and right["analyzed"] == 2
    a, b = feature_cache(home), feature_cache(cloud)
    assert a.keys() == b.keys() and len(a) == 2*BULK+3
    assert a[recording("extra")] == (145, 0) and b[recording("later")] == (90, 0)
    assert all(a[k][0] == b[k][0] and a[k][1] != b[k][1] for k in a)
    print("PASS independent feature pages in both directions, unequal IDs, missing track and matching sound profiles",
          flush=True)

    sound(cloud, edit="undoSound", key=saved["key"], version=saved["version"])
    drain(home)
    assert not sound(home)["feedback"]
    assert sound_rows(home)[saved["key"]][0] == "0"
    cloud.stop()
    sound(home, edit="transition", mode="relax")
    measure(home, "hires", bpm=130)
    home.stop()
    cloud.seed(["later"])
    cloud.start()
    # Concurrent offline measurements disagree. Neither can replace the
    # opposite server's own measurement, even after a full rebind.
    measure(cloud, "hires", bpm=117)
    sound(cloud, edit="sound", id=CLOUD["other"], signal="heavy")
    home.start()
    drain(home)
    assert not cloud.account()["pending"] and sound_rows(home) == sound_rows(cloud)
    for room in (cloud, home):
        state = sound(room)
        assert state["analyzed"] == 4 and state["transition"] == "relax" and len(state["feedback"]) == 1
        assert room.events()["sound-1"][0] == room.ids["later"] and len(room.events()) == 6
    measure(cloud, "studio", bpm=150)
    drain(home)
    assert feature_cache(home)[recording("studio")] == (150, 0)
    assert not home.account("unlink")["linked"] and not cloud.account()["linked"]
    measure(home, "remaster", bpm=160)
    sound(cloud, edit="transition", mode="steady")
    assert recording("remaster") not in feature_cache(cloud) and sound(home)["transition"] == "relax"
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert sound(home)["transition"] == "steady"
    assert feature_cache(cloud)[recording("remaster")] == (160, 0)
    assert feature_cache(cloud)[recording("hires")] == (117, 1)
    assert feature_cache(home)[recording("hires")] == (130, 1)
    assert sound_rows(home) == sound_rows(cloud) and len(home.events()) == len(cloud.events()) == 6
    print("PASS reverse feedback and undo, offline changes, local analysis wins, late match and unlink/rebind",
          flush=True)


def role(room, admin):
    with closing(sqlite3.connect(room.directory / "web_accounts.sqlite3")) as db, db:
        db.execute("UPDATE users SET role=?,permissions_json=? WHERE username=?",
                   ("admin" if admin else "user", json.dumps({"allowCloudLibrary": True}), USER))


def exercise_sound_permissions(home, cloud):
    for room in (home, cloud):
        room.initialize(bulk=False)
    measure(home, "later", bpm=80)
    measure(cloud, "extra", bpm=140)
    role(home, False)
    # The missing favorite exists on Home only. A heart can increase the
    # weight of an actual listen, but cannot independently invent a profile.
    home.favorite("later")
    sound(home, edit="transition", mode="rise")
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert cloud.account()["pending"] == 1 and sound(cloud)["transition"] == "rise"
    assert sound(home)["profiles"] == sound(cloud)["profiles"] == []
    now = int(time.time())
    for i in range(4):
        home.play("later", f"private-{i}", 180000, ended=True, at=now-86400*(i+1), utcOffset=480)
    drain(home)
    saved = sound_rows(cloud)
    play = "sound:play:" + hashlib.sha256(b"private-0").hexdigest()
    assert saved[play] == sound_rows(home)[play]
    profiles = sound(home)["profiles"]
    assert profiles == sound(cloud)["profiles"] and sum(p["days"] for p in profiles) == 4
    assert any(p["tags"] for p in profiles)
    assert len(feature_cache(home)) == len(feature_cache(cloud)) == 1
    print("PASS ordinary account missing favorite has no sound profile until listened to on Home", flush=True)

    # The measurement arrives on Home via an independent administrator
    # after a listen. Its private snapshot must sync to this user's Cloud,
    # while the imported library record itself must never be forwarded.
    home.play("other", "before-import", 180000, ended=True, at=now-5*86400, utcOffset=480)
    drain(home)
    key = "sound:play:" + hashlib.sha256(b"before-import").hexdigest()
    assert key not in sound_rows(home) and key not in sound_rows(cloud)
    measure(home, "other", bpm=180, local=False)

    def backfilled():
        if key not in sound_rows(home):
            return False
        drain(home)
        return key in sound_rows(cloud)

    wait_for(backfilled, "late imported measurement did not backfill the private listening profile")
    assert sound_rows(home)[key] == sound_rows(cloud)[key]
    profiles = sound(home)["profiles"]
    assert profiles == sound(cloud)["profiles"] and sum(p["days"] for p in profiles) == 5
    assert any(p["bpm"] > 80 for p in profiles)
    assert feature_cache(home)[recording("other")] == (180, 0)
    assert recording("other") not in feature_cache(cloud)
    print("PASS post-play imported measurement backfills both private profiles without a second play", flush=True)

    role(cloud, False)
    role(home, True)
    sound(cloud, edit="sound", id=CLOUD["extra"], signal="tone")
    drain(home)
    assert len(sound(home)["feedback"]) == 1 and sound_rows(home) == sound_rows(cloud)
    assert len(feature_cache(home)) == 2 and len(feature_cache(cloud)) == 1
    role(cloud, True)
    drain(home)
    assert len(feature_cache(home)) == 3 and len(feature_cache(cloud)) == 2
    assert recording("other") not in feature_cache(cloud)
    print("PASS ordinary account syncs private sound learning without publishing measurements to a shared cache",
          flush=True)


def exercise_sound_rollout(home, cloud, first, binary):
    for room in (home, cloud):
        room.initialize(bulk=False)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    second = cloud if first is home else home
    first.stop()
    first.binary = binary
    first.start()
    measure(first, "other", bpm=108)
    saved = sound(first, edit="sound", id=first.ids["other"], signal="tempo")["feedback"][0]
    sound(first, edit="transition", mode="rise")
    first.play("other", "still-deep", **RADIO)
    second.deep(480, edit="scene", enabled=False)
    drain(home)
    assert first.deep_rows() == second.deep_rows()
    assert second.evidence("still-deep") == first.evidence("still-deep")
    assert sound_rows(first) and not sound_rows(second)
    sound(first, edit="undoSound", key=saved["key"], version=saved["version"])
    sound(first, edit="sound", id=first.ids["other"], signal="quiet")
    drain(home)
    second.stop()
    second.binary = binary
    second.start()
    measure(second, "extra", bpm=134)
    drain(home)
    assert sound_rows(first) == sound_rows(second)
    assert sound_rows(second)[saved["key"]][0] == "0"
    assert sound(second)["transition"] == "rise" and len(sound(second)["feedback"]) == 1
    assert feature_cache(second)[recording("other")] == (108, 0)
    assert feature_cache(first)[recording("extra")] == (134, 0)
    sound(second, edit="transition", mode="steady")
    drain(home)
    assert sound(first)["transition"] == "steady" and len(first.events()) == len(second.events()) == 1
    print(f"PASS linked 0.8.9 pair upgraded {first.name}-first, sound replay, undo and feature negotiation",
          flush=True)


def dna(room, **fields):
    result = room.library("personal-profile", utcOffset=480, **fields)
    assert result["dnaSupported"]
    return result["dna"]


def matching_dna(home, cloud):
    a, b = dna(home), dna(cloud)
    # Catalog coverage, unlike the private profile, is local to a host.
    for key in ("exploration", "adaptive", "longTerm", "recent", "weights", "groups", "feedback", "metrics"):
        assert a[key] == b[key], (key, a[key], b[key])
    assert learning_rows(home, "dna") == learning_rows(cloud, "dna")
    return a


def dna_plays(room, key, prefix, *, days=5):
    now = int(time.time()) - 360
    for i in range(days):
        room.play(key, f"{prefix}-{i}", 180000, ended=True, at=now-i*86400, **RADIO)


def exercise_dna(home, cloud):
    for room, key, warmth in [(home, "later", 90), (cloud, "extra", 25)]:
        room.initialize(bulk=False)
        measure(room, key)
        measure_dna(room, key, warmth=warmth, bulk=True)
        dna_plays(room, key, room.name)
        assert room.library()["dnaSupported"] and dna(room)["analyzed"] == 1
    # Both a passive recommendation and an immediate skip need the feature
    # snapshot from that recommendation, including before a catalog match.
    home.play("later", "dna-skip", 630, endReason="skip", intent="auto", **RADIO)
    cloud.play("extra", "dna-auto", 180000, ended=True, intent="auto", **RADIO)
    dna(home, edit="dnaExploration", mode="curious")
    dna(cloud, edit="dnaAdaptive", enabled=False)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    a, b = feature_cache(home, dna=True), feature_cache(cloud, dna=True)
    assert a.keys() == b.keys() and len(a) == 2*BULK+2
    assert a[recording("extra")] == (25, 0) and b[recording("later")] == (90, 0)
    assert all(a[k][0] == b[k][0] and a[k][1] != b[k][1] for k in a)
    assert dna(home)["analyzed"] == 2 and dna(cloud)["analyzed"] == 1
    assert cloud.account()["pending"] == 6
    state = matching_dna(home, cloud)
    assert state["exploration"] == "curious" and not state["adaptive"]
    assert state["groups"] and state["longTerm"] and state["recent"]
    assert sum(w["percent"] for w in state["weights"]) == 100
    assert any(w["samples"] for w in state["weights"])
    assert state["metrics"]["starts"] == 12 and state["metrics"]["quickSkips"] == 1
    private = learning_rows(home, "dna")
    assert sum(k.startswith("dna:play:") for k in private) == 12
    assert sum(k.startswith("dna:evidence:") for k in private) == 2
    for play in (b"dna-skip", b"dna-auto"):
        suffix = hashlib.sha256(play).hexdigest()
        assert "dna:play:" + suffix in private and "dna:evidence:" + suffix in private
    print("PASS enhanced pages, different IDs, missing song, independent private preferences and matching profiles",
          flush=True)

    group = next(g["key"] for g in state["groups"] if g["key"].startswith("d"))
    vote = dna(home, edit="dna", dnaKey=group, signal="more")["feedback"][0]
    drain(home)
    assert matching_dna(home, cloud)["feedback"][0] == vote
    dna(cloud, edit="undoDna", key=vote["key"], version=vote["version"])
    drain(home)
    assert not matching_dna(home, cloud)["feedback"]
    assert learning_rows(home, "dna")[vote["key"]][0] == "0"
    home.http("/api/control", dict(op="library", action="personal-profile", edit="undoDna",
                                   key=vote["key"], version=vote["version"]), expected=(409,))

    cloud.stop()
    dna(home, edit="dnaAdaptive", enabled=True)
    measure_dna(home, "hires", warmth=53)
    home.stop()
    cloud.seed(["later"], bulk=False)
    cloud.start()
    dna(cloud, edit="dnaExploration", mode="steady")
    dna(cloud, edit="dna", dnaKey=group, signal="mute")
    measure_dna(cloud, "hires", warmth=77)
    home.start()
    drain(home)
    state = matching_dna(home, cloud)
    assert state["adaptive"] and state["exploration"] == "steady" and state["feedback"]
    assert not cloud.account()["pending"]
    assert len(home.events()) == len(cloud.events()) == 12
    assert cloud.events()["home-0"][0] == CLOUD["later"]
    assert feature_cache(home, dna=True)[recording("hires")] == (53, 1)
    assert feature_cache(cloud, dna=True)[recording("hires")] == (77, 1)
    print("PASS enhanced feedback and remote undo, late song match and conflicting independent measurements",
          flush=True)

    assert not home.account("unlink")["linked"]
    measure_dna(cloud, "studio", warmth=86)
    dna(home, edit="dnaExploration", mode="manual")
    assert recording("studio") not in feature_cache(home, dna=True)
    assert dna(cloud)["exploration"] == "steady"
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert matching_dna(home, cloud)["exploration"] == "manual"
    assert feature_cache(home, dna=True)[recording("studio")] == (86, 0)
    print("PASS enhanced sharing revoked and negotiated again on a fresh binding", flush=True)


def exercise_dna_permissions(home, cloud):
    for room in (home, cloud):
        room.initialize(bulk=False)
    measure(home, "later")
    measure_dna(home, "later", warmth=87)
    measure_dna(cloud, "extra", warmth=72)
    role(home, False)
    dna_plays(home, "later", "private")
    home.play("later", "private-skip", 800, endReason="skip", intent="auto", **RADIO)
    dna(cloud, edit="dnaExploration", mode="curious")
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    assert cloud.account()["pending"] == 6
    profiles = matching_dna(home, cloud)
    assert "dna:evidence:" + hashlib.sha256(b"private-skip").hexdigest() in learning_rows(cloud, "dna")
    assert profiles["exploration"] == "curious" and profiles["groups"]
    assert profiles["metrics"]["starts"] == 6 and profiles["metrics"]["quickSkips"] == 1
    key = next(g["key"] for g in profiles["groups"] if g["key"].startswith("d"))
    saved = dna(cloud, edit="dna", dnaKey=key, signal="less")["feedback"][0]
    drain(home)
    assert matching_dna(home, cloud)["feedback"] == [saved]
    assert len(feature_cache(home, dna=True)) == len(feature_cache(cloud, dna=True)) == 1
    assert recording("later") not in feature_cache(cloud, dna=True)
    dna(home, edit="undoDna", key=saved["key"], version=saved["version"])
    # Receive an enhanced analysis from a different, administrative link
    # after the play. Only the listener's snapshot can cross this binding.
    home.play("other", "late-dna", 180000, ended=True, at=int(time.time())-6*86400, **RADIO)
    drain(home)
    snapshot = "dna:play:" + hashlib.sha256(b"late-dna").hexdigest()
    assert snapshot not in learning_rows(home, "dna") and snapshot not in learning_rows(cloud, "dna")
    measure(home, "other", local=False)
    measure_dna(home, "other", warmth=14, local=False)

    def repaired():
        if snapshot not in learning_rows(home, "dna"):
            return False
        drain(home)
        return snapshot in learning_rows(cloud, "dna")

    wait_for(repaired, "late enhanced measurement did not reach ordinary user's private snapshots")
    updated = matching_dna(home, cloud)
    assert not updated["feedback"] and updated["metrics"]["starts"] == 7
    assert sum(g["key"].startswith("d") for g in updated["groups"]) == 2
    assert json.loads(learning_rows(cloud, "dna")[snapshot][0])["warmth"] == 14
    role(cloud, False)
    role(home, True)
    dna(home, edit="dnaAdaptive", enabled=False)
    drain(home)
    assert not matching_dna(home, cloud)["adaptive"]
    assert len(feature_cache(home, dna=True)) == 2 and len(feature_cache(cloud, dna=True)) == 1
    role(cloud, True)
    drain(home)
    assert len(feature_cache(home, dna=True)) == 3 and len(feature_cache(cloud, dna=True)) == 2
    assert recording("other") not in feature_cache(cloud, dna=True)
    print("PASS ordinary account shares private enhanced evidence after late import, no global promotion or relay",
          flush=True)


def exercise_dna_checkpoints(home, cloud):
    for room in (home, cloud):
        room.initialize(bulk=False)
    role(home, False)
    # Only Cloud can look up the measurements. Home must learn from the
    # account's private snapshots even when an existing play is updated.
    for key, warmth in [("other", 84), ("extra", 19), ("studio", 51)]:
        measure(cloud, key)
        measure_dna(cloud, key, warmth=warmth)
    now = int(time.time())
    finished, skipped, marker = "checkpoint-end", "checkpoint-skip", "checkpoint-marker"
    end_at, skip_at = now-3*86400, now-2*86400
    home.play("other", finished, 4000, at=end_at, **RADIO)
    home.play("extra", skipped, 4000, at=skip_at, intent="auto", **RADIO)
    home.play("studio", marker, 180000, at=now-86400, ended=True, **RADIO)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)

    def suffix(play):
        return hashlib.sha256(play.encode()).hexdigest()

    def snapshots():
        return {**sound_rows(home), **learning_rows(home, "dna")}

    # The marker is in the same first page as both four-second checkpoints.
    # Its snapshot proves Cloud already inspected the initial playback IDs.
    observed = "dna:play:" + suffix(marker)
    wait_for(lambda: observed in learning_rows(cloud, "dna"), "Cloud did not inspect initial plays")
    drain(home)
    complete = "dna:play:" + suffix(finished)
    quick = "dna:play:" + suffix(skipped)
    assert observed in snapshots() and not {complete, quick}.intersection(snapshots())
    assert len(cloud.events()) == 3 and cloud.events()[finished][1] == cloud.events()[skipped][1] == 4000

    # No new IDs or measurements. One update crosses the duration threshold,
    # the other adds only the skip reason to the same four seconds.
    home.play("other", finished, 180000, at=end_at, ended=True, **RADIO)
    home.play("extra", skipped, 4000, at=skip_at, intent="auto", endReason="skip", **RADIO)
    drain(home)
    assert cloud.events()[finished][1] == 180000 and cloud.evidence(skipped)[0] == "skip"
    expected = {complete, quick, "sound:play:" + suffix(finished), "dna:evidence:" + suffix(skipped)}

    def returned():
        if not expected.issubset({**sound_rows(cloud), **learning_rows(cloud, "dna")}):
            return False
        drain(home)
        return expected.issubset(snapshots())

    wait_for(returned, "Cloud did not return private evidence for updated completion and skip checkpoints")
    private = snapshots()
    assert "sound:play:" + suffix(skipped) not in private
    assert json.loads(private[complete][0])["warmth"] == 84 and json.loads(private[quick][0])["warmth"] == 19
    assert len(home.events()) == len(cloud.events()) == 3
    assert not feature_cache(home) and not feature_cache(home, dna=True)
    assert sound(home)["profiles"] == sound(cloud)["profiles"]
    metrics = matching_dna(home, cloud)["metrics"]
    assert metrics["starts"] == 3 and metrics["quickSkips"] == 1
    print("PASS updated play IDs return private evidence for both completion and a four-second skip", flush=True)


def exercise_dna_rollout(home, cloud, first, binary):
    for room in (home, cloud):
        room.initialize(bulk=False)
    measure(first, "other", bpm=122)
    home.account("link", code=cloud.account("issue")["code"])
    drain(home)
    second = cloud if first is home else home
    assert feature_cache(second)[recording("other")] == (122, 0)
    first.stop()
    first.binary = binary
    first.start()
    measure_dna(first, "other", warmth=81)
    dna_plays(first, "other", "rollout")
    first.play("other", "rollout-skip", 520, endReason="skip", intent="auto", **RADIO)
    group = next(g["key"] for g in dna(first)["groups"] if g["key"].startswith("d"))
    saved = dna(first, edit="dna", dnaKey=group, signal="more")["feedback"][0]
    dna(first, edit="dnaExploration", mode="steady")
    sound(second, edit="transition", mode="rise")
    measure(second, "extra", bpm=74)
    drain(home)
    assert sound(first)["transition"] == "rise" and feature_cache(first)[recording("extra")] == (74, 0)
    assert sound_rows(first) == sound_rows(second) and len(second.events()) == 6
    assert first.evidence("rollout-skip") == second.evidence("rollout-skip")
    assert learning_rows(first, "dna") and not learning_rows(second, "dna")
    dna(first, edit="undoDna", key=saved["key"], version=saved["version"])
    dna(first, edit="dnaAdaptive", enabled=False)
    drain(home)
    second.stop()
    second.binary = binary
    second.start()
    measure_dna(second, "extra", warmth=27)
    drain(home)
    state = matching_dna(home, cloud)
    assert state["exploration"] == "steady" and not state["adaptive"] and not state["feedback"]
    assert state["metrics"]["starts"] == 6 and state["metrics"]["quickSkips"] == 1
    assert "dna:evidence:" + hashlib.sha256(b"rollout-skip").hexdigest() in learning_rows(second, "dna")
    assert learning_rows(second, "dna")[saved["key"]][0] == "0"
    assert feature_cache(second, dna=True)[recording("other")] == (81, 0)
    assert feature_cache(first, dna=True)[recording("extra")] == (27, 0)
    dna(second, edit="dnaExploration", mode="manual")
    drain(home)
    assert matching_dna(home, cloud)["exploration"] == "manual" and len(first.events()) == len(second.events()) == 6
    print(f"PASS linked 0.8.10 pair upgraded {first.name}-first, basic sync during rollout and enhanced replay",
          flush=True)


def scenario(binary, exercise_case, legacy=None, older=None):
    with tempfile.TemporaryDirectory(prefix="lr-cross-sync-") as tmp:
        cloud = Room(legacy if older == "cloud" else binary, Path(tmp), "cloud", CLOUD)
        home = Room(legacy if older == "home" else binary, Path(tmp), "home", HOME, cloud)
        try:
            if older:
                exercise_case(home, cloud, home if older == "home" else cloud)
            else:
                exercise_case(home, cloud)
        finally:
            home.stop()
            cloud.stop()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--legacy", type=Path, help="also test upgrading a 0.8.6 Home and Cloud")
    parser.add_argument("--legacy087", type=Path, help="also test both upgrade orders of a linked 0.8.7 pair")
    parser.add_argument("--legacy088", type=Path, help="also test both upgrade orders of a linked 0.8.8 pair")
    parser.add_argument("--legacy089", type=Path, help="also test both upgrade orders of a linked 0.8.9 pair")
    parser.add_argument("--legacy0810", type=Path, help="also test both upgrade orders of a linked 0.8.10 pair")
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    if not __debug__:
        parser.error("Run without -O so assertions are enabled")
    scenario(binary, exercise)
    scenario(binary, exercise_learning)
    scenario(binary, exercise_radio)
    scenario(binary, exercise_deep)
    scenario(binary, exercise_pending_deep)
    scenario(binary, exercise_pending_pause)
    scenario(binary, exercise_sound)
    scenario(binary, exercise_sound_permissions)
    scenario(binary, exercise_dna)
    scenario(binary, exercise_dna_permissions)
    scenario(binary, exercise_dna_checkpoints)
    if args.legacy:
        legacy = args.legacy.resolve(strict=True)
        for older in ("home", "cloud"):
            scenario(binary, exercise_rollout, legacy, older)
        scenario(legacy, lambda home, cloud: exercise_existing_pair(home, cloud, binary))
    if args.legacy087:
        legacy = args.legacy087.resolve(strict=True)
        for first in ("home", "cloud"):
            scenario(legacy, lambda home, cloud, peer: exercise_radio_rollout(home, cloud, peer, binary), legacy, first)
    if args.legacy088:
        legacy = args.legacy088.resolve(strict=True)
        for first in ("home", "cloud"):
            scenario(legacy, lambda home, cloud, peer: exercise_deep_rollout(home, cloud, peer, binary), legacy, first)
    if args.legacy089:
        legacy = args.legacy089.resolve(strict=True)
        for first in ("home", "cloud"):
            scenario(legacy, lambda home, cloud, peer: exercise_sound_rollout(home, cloud, peer, binary), legacy, first)
    if args.legacy0810:
        legacy = args.legacy0810.resolve(strict=True)
        for first in ("home", "cloud"):
            scenario(legacy, lambda home, cloud, peer: exercise_dna_rollout(home, cloud, peer, binary), legacy, first)


if __name__ == "__main__":
    main()
