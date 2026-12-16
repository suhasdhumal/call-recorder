"""Background worker: transcribe each new recording on the VM's CPU, then summarise and score it.

Runs as its own container (deploy/docker-compose.yml: `worker`), sharing the data volume with the web app.
Audio is decrypted only into memory/tmpfs for the duration of one transcription.

    python -m app.worker            # loop forever
    python -m app.worker --once     # process the queue and exit
"""
from __future__ import annotations

import logging
import os
import sys
import tempfile
import time

from . import insights
from .config import settings
from .store import Store

log = logging.getLogger("worker")


class WhisperTranscriber:
    """faster-whisper (CTranslate2, int8) on ARM. Model downloads once into WHISPER_CACHE."""

    def __init__(self):
        from faster_whisper import WhisperModel   # heavy import: only in the worker image
        self.name = os.environ.get("WHISPER_MODEL", "small")
        self.model = WhisperModel(self.name, device="cpu", compute_type="int8",
                                  cpu_threads=int(os.environ.get("WHISPER_THREADS", "3")),
                                  download_root=os.environ.get("WHISPER_CACHE", "/models"))

    def __call__(self, path: str) -> tuple[str, list[dict]]:
        lang = os.environ.get("WHISPER_LANGUAGE") or None      # None = detect (en / hi / mr ...)
        segs, info = self.model.transcribe(path, language=lang, vad_filter=True, beam_size=1,
                                           condition_on_previous_text=False)
        out = [{"start": round(s.start, 1), "end": round(s.end, 1), "text": s.text.strip()} for s in segs]
        return info.language, out


def process(store: Store, rid: str, transcribe) -> None:
    row = store.get(rid)
    if not row:
        return
    suffix = {"audio/webm": ".webm", "audio/ogg": ".ogg", "audio/mpeg": ".mp3", "audio/wav": ".wav"}.get(row["mime"], ".m4a")
    with tempfile.NamedTemporaryFile(suffix=suffix) as f:
        f.write(store.audio(rid))
        f.flush()
        language, segments = transcribe(f.name)
    text = "\n".join(s["text"] for s in segments)
    summary, actions, engine = insights.summarize(text)
    c = store.contact(row["contact"]) if row["contact"] else None
    score, reasons = insights.spam_signals(text, row["duration_s"], row["contact"],
                                           store.calls_from(row["contact"]) if row["contact"] else 0,
                                           bool(c and c["spam"]))
    store.save_insights(rid, language=language, transcript=text, segments=segments, summary=summary,
                        actions=actions, spam_score=score, spam_reasons=reasons,
                        engine=f"whisper:{getattr(transcribe, 'name', '?')}+{engine}")
    log.info("done %s: %d segments, lang=%s, spam=%.2f", rid, len(segments), language, score)


def run(once: bool = False, transcribe=None) -> None:
    store = Store(settings.data_dir, settings.master_key)
    store.reset_stuck()
    transcribe = transcribe or WhisperTranscriber()
    while True:
        rid = store.next_pending()
        if rid is None:
            if once:
                return
            time.sleep(10)
            continue
        try:
            process(store, rid, transcribe)
        except Exception as e:
            log.exception("failed %s", rid)
            store.fail_insights(rid, f"{type(e).__name__}: {e}")


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(levelname)s %(message)s")
    run(once="--once" in sys.argv)
