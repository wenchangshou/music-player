"""FFmpeg worker integration, temporary loopback server and generated test pulses only."""
from cross_sync_e2e import CLOUD, HOME, Room, USER, drain, dna, feature_cache, learning_rows, sound, sound_rows, wait_for
from pathlib import Path
from contextlib import closing
from array import array
import http.client
import json
import math
import sqlite3
import sys
import tempfile
import time
import wave


def switch(room, enabled):
    with closing(http.client.HTTPConnection("127.0.0.1", room.port, timeout=15)) as conn:
        conn.request('POST','/admin/api/sound',json.dumps(dict(enabled=enabled)),
                     {'X-Sound-Analysis':'1','Content-Type':'application/json','Cookie':room.cookie})
        response = conn.getresponse()
        assert response.status == 200, response.status
        assert json.loads(response.read())['enabled'] == enabled


def write_test_signal(path):
    # 12 seconds of constant high-frequency sound followed by 48 seconds
    # of 80 Hz pulses at 120 BPM. Only the CUE region should contribute.
    sr = 12000
    with wave.open(str(path), "wb") as wav:
        wav.setparams((1,2,sr,0,"NONE","NONE"))
        for sec in range(60):
            hz = 3000 if sec < 12 else 80
            pcm = array('h',(int((11000 if sec < 12 or i%(sr//2) < sr//10 else 400)
                                  * math.sin(2*math.pi*hz*i/sr)) for i in range(sr)))
            if sys.byteorder != "little":
                pcm.byteswap()
            wav.writeframes(pcm.tobytes())


def run(binary):
    with tempfile.TemporaryDirectory(prefix='lr-measure-') as tmp:
        cloud = Room(binary,Path(tmp),'cloud',CLOUD)
        home = Room(binary,Path(tmp),'home',HOME,cloud)
        try:
            for room in (home, cloud):
                room.initialize(bulk=False)
                room.stop()
                with closing(sqlite3.connect(room.db)) as db, db:
                    db.execute("UPDATE source_tracks SET meta_json=json_set(meta_json,'$.cueTrack',2,'$.cueStart',12,'$.cueEnd',60,'$.duration',48) WHERE id=?", (room.ids['studio'],))
                if room is home:
                    write_test_signal(home.directory/'music'/'studio.wav')
                room.start()
            for room in (home,cloud):
                assert not room.http('/admin/api/sound')['enabled']
                room.http('/admin/api/sound',dict(enabled=True),expected=(403,))
                assert not feature_cache(room) and not feature_cache(room, dna=True)
            print("PASS opt-in worker, admin write header required, no results before opt-in")
            home.favorite('studio')
            home.play('studio','before-analysis',44000,ended=True)
            assert not sound(home)['profiles']
            before = home.library()['personalRevision']
            switch(home,True)
            wait_for(lambda: home.http('/admin/api/sound')['analyzed']==1,'CUE measurement')
            switch(home,False)
            assert before != home.library()['personalRevision']
            info = home.library(section="fromTrack",seedId=HOME['studio'])['seedSound']
            assert info['bpm'] == 120 and info['bass']>=70 and info['brightness']<30, info
            assert info['pulse'] > 60 and info['dynamics'] > 60
            assert len(sound(home)['profiles'])==1
            assert any(k.startswith('sound:play:') for k in sound_rows(home))
            assert home.http('/admin/api/sound')['enhanced'] == 1
            assert next(iter(feature_cache(home,dna=True).values()))[0] >= 95
            assert any(k.startswith('dna:play:') for k in learning_rows(home, "dna"))
            assert any(g["key"].startswith("d") for g in dna(home)["groups"])
            print("PASS enhanced low-band measurement, snapshot after analysis, active acoustic group")
            print("PASS real FFmpeg, bounded CUE segments, synthetic 120 BPM, analysis after play", info)
            # Simulate an upgrade with a successful v9 job. Backfill only
            # the missing enhanced analysis and retain the v9 timestamp.
            home.stop()
            with closing(sqlite3.connect(home.db)) as db, db:
                base = db.execute("SELECT value,updated_at FROM sound_features").fetchall()
                assert len(base) == 1
                assert db.execute("SELECT COUNT(*) FROM sound_jobs WHERE retry=9223372036854775807").fetchone()[0] == 1
                db.execute("DELETE FROM dna_features")
                db.execute("DELETE FROM dna_jobs")
            home.start()
            assert home.http('/admin/api/sound')['enhanced'] == 0
            switch(home,True)
            wait_for(lambda: home.http('/admin/api/sound')['enhanced']==1,'upgrade backfill')
            switch(home,False)
            with closing(sqlite3.connect(home.db)) as db:
                assert db.execute("SELECT value,updated_at FROM sound_features").fetchall() == base
            print("PASS v9 successful job backfilled without changing original measurements")
            home.stop()
            home.start()
            assert not home.http('/admin/api/sound')['enabled']
            assert len(feature_cache(home))==1
            home.account('link',code=cloud.account('issue')['code'])
            drain(home)
            peer = cloud.library(section="fromTrack",seedId=CLOUD['studio'])['seedSound']
            assert peer==info and sound(home)['profiles']==sound(cloud)['profiles']
            assert not list((cloud.directory/'music').iterdir())
            assert list(feature_cache(cloud).values())==[(120,0)]
            assert cloud.http('/admin/api/sound')['received']==1
            assert cloud.http('/admin/api/sound')['enhanced'] == 1
            assert list(feature_cache(cloud,dna=True).values())[0][1] == 0
            assert dna(home)["groups"] == dna(cloud)["groups"]
            print("PASS pause and restart, remote metadata match across IDs, receive-only peer has no audio")
        finally:
            home.stop()
            cloud.stop()


if __name__=='__main__':
    run(Path(sys.argv[1]).resolve(strict=True))
