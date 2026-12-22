"""Локальный выбор GigaAM и резервная расшифровка без сети."""
import numpy as np
import pytest
from uzel.stt.base import TranscriptionResult, TranscriptionError
from uzel.stt.giga import HybridSTT
from uzel.stt.router import build_router
from uzel.config import Settings

class Whisper:
    is_cloud=False
    def __init__(self):self.calls=[]
    def available(self):return True
    def unload(self):return False
    def transcribe(self,x,sr,lang):
        self.calls.append(lang)
        return TranscriptionResult("whisper",lang or "fr","local",len(x)/sr,0)

def test_russian(tmp_path,monkeypatch):
    legacy=Whisper()
    app=HybridSTT(tmp_path,legacy)
    monkeypatch.setattr(app,"_recognize",lambda x:"Наш текст")
    r=app.transcribe(np.zeros(80000),16000,"ru")
    assert r.text=="Наш текст" and r.backend=="giga-v4" and not legacy.calls
    assert r.language=="ru" and r.audio_seconds==5

@pytest.mark.parametrize("language",["en","es","de","fr","zh","ja",None])
def test_keep_other_languages(tmp_path,language,monkeypatch):
    app=HybridSTT(tmp_path,Whisper())
    monkeypatch.setattr(app,"_recognize",lambda x:pytest.fail("Лишний вызов"))
    assert app.transcribe(np.zeros(32000),16000,language).text=="whisper"

@pytest.mark.parametrize("prob",[0.62,0.96])
def test_auto(tmp_path,prob,monkeypatch):
    app=HybridSTT(tmp_path,Whisper())
    monkeypatch.setattr(app,"_detect",lambda x:("ru",prob))
    monkeypatch.setattr(app,"_recognize",lambda x:"Привет")
    r=app.transcribe(np.ones(90000),16000,None)
    assert r.text==("Привет" if prob>0.9 else "whisper")
    if prob>0.9:assert r.raw["language_probability"]==prob

def test_missing_or_damaged(tmp_path):
    root=tmp_path/"giga-v4"
    root.mkdir()
    for file in ("model.int8.onnx","tokens.txt"):(root/file).write_bytes(b"bad")
    app=HybridSTT(tmp_path,Whisper())
    assert app.transcribe(np.zeros(64000),16000,"ru").backend=="local"
    assert app.failed and app.available()
    assert not app.unload()
    disabled=Settings(local_giga_enabled=False,local_model_dir=tmp_path)
    assert not isinstance(build_router(disabled).backends[0],HybridSTT)
    assert isinstance(build_router(disabled.model_copy(update={"local_giga_enabled":True})).backends[0],HybridSTT)

def test_empty(tmp_path,monkeypatch):
    app=HybridSTT(tmp_path,Whisper())
    monkeypatch.setattr(app,"_recognize",lambda x:"  ")
    assert app.transcribe(np.zeros(64000),16000,"ru").backend=="local"
    assert not app.failed

def test_long(tmp_path,monkeypatch):
    app=HybridSTT(tmp_path,Whisper())
    monkeypatch.setattr(app,"_recognize",lambda x:pytest.fail("Слишком длинная запись"))
    assert app.transcribe(np.zeros(16000*65),16000,"ru").backend=="local"
