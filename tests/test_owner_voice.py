"""Владелец: только локальный звук и осторожная атрибуция."""
import json
from pathlib import Path

import numpy as np
import pytest
from uzel import owner_voice as ov
from uzel.storage import Storage


def test_intervals():
    # Каждый балл принадлежит трёхсекундному окну. Одиночный пик отбрасываем.
    spans, whole = ov.decide([(0,.8), (1.5,.7), (3,.2), (4.5,.75)], .60)
    assert spans == [(0,4.5)] and not whole
    assert ov.decide([(0,.8)], .60) == ([],False)
    assert ov.decide([(0,.8),(1.5,.72),(3,.78)], .60) == ([(0,6)], True)
    assert ov.decide([(0,.8),(1.5,.71),(3,.18),(4.5,.8),(6,.72)], .6) == ([(0,4.5),(4.5,9)],False)
    assert ov.decide([(0,.8),(1.5,np.nan)], .6) == ([],False)


def test_no_profile(settings):
    with Storage(settings.db_path) as db:
        assert ov.refresh(db,settings) == {}
        assert not (settings.data_dir/'voice').exists()


@pytest.mark.parametrize("confirmed", [True,False])
def test_local_only(settings,monkeypatch,confirmed):
    folder = settings.data_dir/'voice'
    folder.mkdir(parents=True)
    (folder/'profile.json').write_text(json.dumps(dict(confirmed=confirmed, name="Владелец", threshold=.6,
        centers=[[1.,0.]])),encoding="utf-8")
    calls=[]
    def load(path):
        calls.append(Path(path).name)
        if 'bad' in str(path): raise ValueError()
        return np.sin(np.arange(16000*6)*.1)
    monkeypatch.setattr(ov, "read_audio",load)
    monkeypatch.setattr(ov, "encoder",lambda p: lambda x: np.array([1.,0.]))
    with Storage(settings.db_path) as db:
        ids=[]
        for i,k in enumerate(['yes','private','manual','bad','short']):
            path=settings.audio_dir/(k+'.wav')
            path.parent.mkdir(exist_ok=True)
            path.touch()
            start=1000+i*10
            uid=db.add_utterance(uid="t",started_at=start,ended_at=start+(2 if k=='short' else 6),
                                 speech_seconds=6,audio_path=str(path),is_private=k=='private')
            db.set_transcript(uid,text='Секретные слова',language='ru',backend='test')
            ids.append(uid)
        person=db.upsert_person("Другой")
        db.set_speaker(ids[2],person)
        labels=ov.refresh(db,settings)
        assert ('private.wav' not in calls and 'manual.wav' not in calls and 'short.wav' not in calls)
        assert (ids[0] in labels) == confirmed
        assert not set(labels).intersection(ids[1:])
        assert (db.find_person("Владелец") is not None)==confirmed
        assert db._conn.execute("select speaker_id from utterances where id=?",(ids[2],)).fetchone()[0]==person
        assert db.get_utterance(ids[0]).text=='Секретные слова'
        n=calls.count("yes.wav")
        ov.refresh(db,settings)
        assert n==1 and calls.count("yes.wav")==1
        report=(folder/'Где я говорю.html').read_text(encoding="utf-8")
        assert "Секретные слова" not in report and "private.wav" not in report and "yes.wav" in report


def test_bad_profile_cannot_stop_worker(settings):
    folder=settings.data_dir/'voice'
    folder.mkdir(parents=True)
    (folder/'profile.json').write_text('{',encoding="utf-8")
    with Storage(settings.db_path) as db:
        assert ov.safe_refresh(db,settings) == {}
