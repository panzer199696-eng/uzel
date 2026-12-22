"""Время звонка на общей моно-дорожке и локальная модель разбора."""
import json
import numpy as np
import pytest
from uzel import owner_voice as ov
from uzel.storage import Storage


def test_call_on_common_track(settings, monkeypatch):
    folder = settings.data_dir / "voice"
    folder.mkdir(parents=True)
    (folder/"profile.json").write_text(json.dumps(dict(confirmed=True, name="Владелец",
        threshold=.63, centers=[[1.,0.]])),encoding="utf-8")
    settings.calls_dir.mkdir()
    path = settings.calls_dir / "test.mp3"
    path.touch()
    seq = iter([[1,0]]*3+[[0,1]]*2+[[1,0]]*2)
    monkeypatch.setattr(ov, "encoder", lambda p:lambda x:np.asarray(next(seq)))
    monkeypatch.setattr(ov, "read_audio", lambda p:np.sin(np.arange(12*16000)*.3))
    with Storage(settings.db_path) as db:
        db.add_call(call_id="test", uid='t', started_at=100, ext="mp3",audio_path=str(path),n_bytes=20,duration_s=12)
        cid = db.open_conversation(uid='t',started_at=100,source="call")
        db.update_call("test",conversation_id=cid)
        def add(a,b):
            i = db.add_utterance(uid="t",started_at=100+a,ended_at=100+b,speech_seconds=b-a,conversation_id=cid)
            db.set_transcript(i,text="слова",language="ru",backend="test")
            return i
        first, mixed = add(0,6), add(6,12)
        assert ov.refresh(db,settings,only_call="other")=={}
        assert ov.refresh(db,settings,only_call="test")=={first:"Вероятно, я: "}
        assert db._conn.execute("SELECT speaker_id FROM utterances WHERE id=?",(mixed,)).fetchone()[0] is None
        page = (folder/"Где я говорю.html").read_text(encoding="utf-8")
        assert "test.mp3" in page and "7.5, 12" in page
        db._conn.execute("UPDATE utterances SET is_private=1 WHERE id=?", (mixed,))
        assert ov.refresh(db,settings)=={}
        assert "test.mp3" not in (folder/"Где я говорю.html").read_text(encoding="utf-8")


def test_local_model_without_flag(settings,monkeypatch):
    from uzel import local_ollama as lo
    monkeypatch.setattr(lo, "_tags",lambda url:pytest.fail("сеть без настройки"))
    with lo.for_batch(settings):
        assert settings.ollama_url=='http://127.0.0.1:11434'


def test_local_model_reverts_after_failure(settings,monkeypatch):
    from uzel import local_ollama as lo
    path = settings.data_dir / "run"
    path.mkdir(parents=True,exist_ok=True)
    (path/"ollama-direct.flag").touch()
    normal=settings.ollama_url
    monkeypatch.setattr(lo,"_tags",lambda url:[] if url==normal else [settings.ollama_model])
    closed=[]
    class Proc:
        def poll(self): return None
        def terminate(self): closed.append(True)
        def wait(self,timeout): return 0
    monkeypatch.setattr(lo,"_start",lambda host:Proc())
    with pytest.raises(ValueError):
        with lo.for_batch(settings):
            assert settings.ollama_url.startswith('http://127.0.0.1:') and settings.ollama_url!=normal
            raise ValueError()
    assert settings.ollama_url==normal and closed==[True]
