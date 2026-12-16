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

from . import drive, insights
from . import config
from .store import Store

log = logging.getLogger("worker")


class WhisperTranscriber:
    """faster-whisper (CTranslate2, int8) on ARM. Model downloads once into WHISPER_CACHE.

    Language: English is primary, Hindi and Marathi supported, Hinglish detected. Whisper's detector is limited to
    WHISPER_LANGUAGES (default en,hi,mr) so Indian-accented English or Marathi isn't mislabelled Urdu/Nepali.
    WHISPER_LANGUAGE forces one language for every call.
    """

    def __init__(self):
        from faster_whisper import WhisperModel   # heavy import: only in the worker image
        self.name = os.environ.get("WHISPER_MODEL", "small")
        self.allowed = tuple(x.strip() for x in os.environ.get("WHISPER_LANGUAGES", "en,hi,mr").split(",") if x.strip())
        self.model = WhisperModel(self.name, device="cpu", compute_type="int8",
                                  cpu_threads=int(os.environ.get("WHISPER_THREADS", "3")),
                                  download_root=os.environ.get("WHISPER_CACHE", "/models"))

    def detect(self, path: str) -> str:
        forced = os.environ.get("WHISPER_LANGUAGE", "").strip()
        if forced:
            return forced
        try:
            from faster_whisper import decode_audio
            _, _, probs = self.model.detect_language(decode_audio(path), vad_filter=True,
                                                     language_detection_segments=3)
            return insights.pick_language(dict(probs), self.allowed)
        except Exception as e:   # older faster-whisper: let transcribe() detect on its own
            log.info("language pre-detection unavailable: %s", e)
            return ""

    def __call__(self, path: str) -> tuple[str, list[dict]]:
        lang = self.detect(path)
        # Hinglish: decode as Hindi, nudged towards Roman script by a Roman-Hinglish prompt.
        prompt = os.environ.get("WHISPER_HINGLISH_PROMPT",
                                "Haan ji, main kal aapko call karunga. Okay, payment kal tak ho jayega, theek hai?")
        segs, info = self.model.transcribe(path, language=("hi" if lang == "hinglish" else lang or None),
                                           vad_filter=True, beam_size=int(os.environ.get("WHISPER_BEAM", "2")),
                                           condition_on_previous_text=False,
                                           initial_prompt=prompt if lang == "hinglish" else None)
        out = [{"start": round(s.start, 1), "end": round(s.end, 1), "text": s.text.strip()} for s in segs]
        return lang or info.language, out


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
    language = insights.label_language(language, text)
    summ = insights.summarize(text, language)
    c = store.contact(row["contact"]) if row["contact"] else None
    score, reasons = insights.spam_signals(text, row["duration_s"], row["contact"],
                                           store.calls_from(row["contact"]) if row["contact"] else 0,
                                           bool(c and c["spam"]))
    if summ["intent"] in ("spam", "fraud") and score < 1.0:
        score, reasons = round(min(1.0, score + 0.3), 2), [*reasons, f"AI judged the call as {summ['intent']}"]
    store.save_insights(rid, language=language, transcript=text, segments=segments, summary=summ["summary"],
                        summary_local=summ["summary_local"], intent=summ["intent"], actions=summ["actions"],
                        spam_score=score, spam_reasons=reasons,
                        engine=f"whisper:{getattr(transcribe, 'name', '?')}+{summ['engine']}")
    auto_block(store, row, score, c)
    log.info("done %s: %d segments, lang=%s, spam=%.2f", rid, len(segments), language, score)


def auto_block(store: Store, row: dict, score: float, existing: dict | None) -> None:
    """Spam handled on the owner's behalf: a clearly spammy unknown number joins the caller book as spam, which
    the phone's screening service downloads and rejects next time. Never touches a contact the owner labelled."""
    threshold = float(os.environ.get("SPAM_AUTO_BLOCK_SCORE", "0.8"))
    number = (row.get("contact") or "").strip()
    if threshold <= 0 or score < threshold or not insights.looks_like_number(number):
        return
    if existing and (existing["label"] or existing["spam"]):
        return
    store.set_contact(number, "Auto-blocked", True, f"spam score {score:.2f} on {row['started_at'][:10]}")


def run(once: bool = False, transcribe=None) -> None:
    store = Store(config.settings.data_dir, config.settings.master_key)
    store.reset_stuck()
    transcribe = transcribe or WhisperTranscriber()
    last_drive = 0.0
    while True:
        rid = store.next_pending()
        if rid is not None:
            try:
                process(store, rid, transcribe)
            except Exception as e:
                log.exception("failed %s", rid)
                store.fail_insights(rid, f"{type(e).__name__}: {e}")
        if rid is not None or time.time() - last_drive > 300:     # right after each call, else every 5 min
            try:
                drive.sync_pending(store, config.settings.master_key)
            except Exception:
                log.exception("drive sync failed")
            last_drive = time.time()
        if rid is None:
            if once:
                return
            time.sleep(10)


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(levelname)s %(message)s")
    run(once="--once" in sys.argv)
