"""Локальный поиск интервалов речи владельца в звонках и записях кулона."""
from __future__ import annotations

import hashlib
import json
import logging
import sqlite3
import time
from contextlib import closing
from pathlib import Path

import numpy as np

log = logging.getLogger(__name__)
MODEL = 'wespeaker_en_voxceleb_resnet34_LM.onnx'
MODEL_SHA = 'ce2c5db3fb2c438f1d58de35577c951bc27ea0d41ef74968de4a480a1a59e39b'
SR = 16000
WINDOW = 3
STEP = 1.5


def encoder(folder):
    """Модель ставится отдельно. На рабочем пути скачиваний нет."""
    import sherpa_onnx as sh

    path = folder / MODEL
    if hashlib.sha256(path.read_bytes()).hexdigest() != MODEL_SHA:
        raise ValueError('Модель голоса повреждена')
    model = sh.SpeakerEmbeddingExtractor(sh.SpeakerEmbeddingExtractorConfig(
        model=str(path), num_threads=1, provider='cpu'))

    def encode(samples):
        stream = model.create_stream()
        stream.accept_waveform(SR, samples)
        stream.input_finished()
        if not model.is_ready(stream):
            return None
        vec = np.asarray(model.compute(stream))
        norm = np.linalg.norm(vec)
        return vec / norm if norm > 0 else None
    return encode


def read_audio(path):
    from .calls import decode_call_audio
    return decode_call_audio(path, SR)


def decide(scores, threshold):
    """Два соседних окна или больше. Провал внутри означает разные фрагменты."""
    spans = []
    pending = []
    for pos, sim in [*scores, (0, -1)]:
        if np.isfinite(sim) and sim >= threshold:
            pending.append(pos)
        else:
            if len(pending) >= 2:
                spans.append((pending[0], pending[-1]+WINDOW))
            pending.clear()
    whole = bool(spans) and all(s >= threshold for _,s in scores)
    return spans, whole


def scan(samples, encode, centers, stop):
    """Окна с перекрытием. Тишина прерывает последовательность совпадений."""
    last = len(samples) - WINDOW*SR
    if last < int(STEP*SR):
        return []
    starts = list(range(0, last+1, int(STEP*SR)))
    if last > starts[-1]:
        if last-starts[-1] < SR*.7:
            starts[-1] = last
        else:
            starts.append(last)
    scores = []
    for n,start in enumerate(starts):
        if n%10 == 0 and stop():
            raise InterruptedError()
        x = samples[start:start+WINDOW*SR]
        vec = encode(x) if np.std(x) >= .003 else None
        val = float((centers @ vec).max()) if vec is not None else -1
        scores.append((round(start/SR,3), round(val,5) if np.isfinite(val) else -1))
    return scores


def _sources(db):
    # Не читаем даже общую дорожку звонка, если часть помечена приватной.
    for r in db.execute("""SELECT call_id,started_at,duration_s,conversation_id,audio_path
            FROM calls k WHERE audio_path IS NOT NULL AND NOT EXISTS
            (SELECT 1 FROM utterances u WHERE u.conversation_id=k.conversation_id
            AND u.is_private=1) ORDER BY started_at DESC"""):
        yield 'call', *r
    for r in db.execute("""SELECT u.id,u.started_at,u.ended_at-u.started_at,u.conversation_id,u.audio_path
            FROM utterances u LEFT JOIN conversations c ON u.conversation_id=c.id
            LEFT JOIN people p ON u.speaker_id=p.id
            WHERE (c.source='pendant' OR u.conversation_id IS NULL)
            AND u.is_private=0 AND u.audio_path IS NOT NULL AND u.status='transcribed'
            AND (u.speaker_id IS NULL OR p.voice_ref='local:owner:v1')
            ORDER BY u.started_at DESC"""):
        yield 'pendant', *r


def _label(db, key, cid, start, scores, threshold, owner, labels):
    # Имена ставим только на целые реплики: без догадок о словах внутри интервала.
    if not owner:
        return
    if key.startswith('call:'):
        rows = db.execute("""SELECT id,started_at,ended_at FROM utterances
            WHERE conversation_id=? AND is_private=0 AND status='transcribed'""", (cid,)).fetchall()
    else:
        rows = db.execute("SELECT id,started_at,ended_at FROM utterances WHERE id=?",
                          (int(key.split(':')[1]),)).fetchall()
    for uid, a, b in rows:
        a, b = a-start, b-start
        if b-a < 4.5:
            continue
        windows = [(t,s) for t,s in scores if t >= a-.02 and t+WINDOW <= b+.02]
        if (len(windows) < 2 or windows[0][0]-a > .5 or b-windows[-1][0]-WINDOW > .5
                or not decide(windows,threshold)[1]):
            continue
        with db:
            db.execute("""INSERT OR IGNORE INTO people(name,voice_ref,created_at)
                          VALUES (?,'local:owner:v1',?)""",(owner,time.time()))
            person = db.execute("SELECT id FROM people WHERE name=? AND voice_ref='local:owner:v1'",
                                (owner,)).fetchone()
            if person is not None:
                saved = db.execute("""UPDATE utterances SET speaker_id=?
                    WHERE id=? AND is_private=0 AND (speaker_id IS NULL OR speaker_id=?)
                    AND NOT EXISTS (SELECT 1 FROM conversations WHERE id=utterances.conversation_id
                                    AND status!='open')""",(person[0],uid,person[0]))
                if saved.rowcount:
                    labels[uid] = 'Вероятно, я: '


def refresh(storage, settings, only_call=None, *, include=None, budget=None):
    """Кэшируем только время и сходство. Открытый профиль не равен подтверждению."""
    folder = settings.data_dir / 'voice'
    profile = folder / 'profile.json'
    if not profile.is_file():
        return {}
    cfg = json.loads(profile.read_text(encoding='utf-8'))
    owner = cfg['name'] if cfg.get('confirmed') is True else None
    centers = np.asarray(cfg['centers'],dtype=float)
    threshold = float(cfg['threshold'])
    if (centers.ndim != 2 or not np.isfinite(centers).all()
        or not np.allclose(np.linalg.norm(centers,axis=1),1) or not .55 <= threshold <= .95):
        raise ValueError('Проверьте образец и порог голоса')
    signature = hashlib.sha256(centers.tobytes()+MODEL_SHA.encode()+b"v1").hexdigest()
    begin = time.monotonic()
    def stop():
        return settings.worker_stop_file.exists() or (budget is not None and time.monotonic()-begin >= budget)
    db = storage._conn
    labels, items = {}, []
    model = None
    stats = dict(call=0, pendant=0, skipped=0, error=0, short=0)
    with closing(sqlite3.connect(folder/'intervals.sqlite',timeout=10)) as cache:
        cache.execute("""CREATE TABLE IF NOT EXISTS clips (
            key TEXT PRIMARY KEY, version TEXT, scores TEXT)""")
        for source, ident, start, duration, cid, raw in list(_sources(db)):
            key = f'{source}:{ident}'
            if duration is not None and duration < 4.5:
                stats['short'] += 1
                continue
            try:
                path = Path(raw).resolve(strict=True)
                root = settings.calls_dir if source=='call' else settings.audio_dir
                if path.parent != root.resolve() or path.suffix.lower() not in {'.mp3','.wav','.m4a','.amr','.ogg','.aac','.opus','.3gp','.flac'}:
                    stats['error'] += 1
                    continue
                stat = path.stat()
                version = f"{signature}:{start}:{stat.st_mtime_ns}:{stat.st_size}"
                result = cache.execute('SELECT scores FROM clips WHERE key=? AND version=?',
                                       (key,version)).fetchone()
                wanted = (only_call is None or key==f'call:{only_call}') and (include is None or key in include)
                if result:
                    scores = json.loads(result[0])
                elif not wanted or stop():
                    stats['skipped'] += 1
                    continue
                else:
                    if model is None:
                        try:
                            model = encoder(folder)
                        except Exception as exc:
                            log.warning('Модуль голоса недоступен (%s)',type(exc).__name__)
                            model = False
                    if model is False:
                        stats['error'] += 1
                        continue
                    scores = scan(read_audio(path),model,centers,stop)
                    with cache:
                        cache.execute('INSERT OR REPLACE INTO clips VALUES (?,?,?)',
                                      (key,version,json.dumps(scores)))
                spans, _ = decide(scores,threshold)
                stats[source] += 1
                if spans:
                    items.append((source,ident,start,cid,path,spans))
                    if wanted:
                        _label(db,key,cid,start,scores,threshold,owner,labels)
            except InterruptedError:
                stats['skipped'] += 1
            except Exception as exc:
                stats['error'] += 1
                log.warning('Пропуск записи при сверке голоса (%s)',type(exc).__name__)
    from .voice_report import render
    render(folder,items,stats,bool(owner))
    log.info('Сверка голоса: %s, подписано %d',stats,len(labels))
    return labels


def safe_refresh(*args, **kwargs):
    try:
        return refresh(*args, **kwargs)
    except Exception as exc:
        log.warning('Сверка голоса пропущена (%s)',type(exc).__name__)
        return {}
