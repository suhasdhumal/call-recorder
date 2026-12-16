"""Call summaries, action items and spam signals from a transcript. Self-hosted only.

summarize() asks a local LLM through Ollama (OLLAMA_URL, e.g. http://ollama:11434) when configured, and otherwise
falls back to an offline extractive summary, so the feature works with no model at all.
"""
from __future__ import annotations

import json
import logging
import os
import re
import urllib.request

log = logging.getLogger("insights")

# Phrases typical of Indian spam / fraud calls (English, Hinglish, Hindi, Marathi). Each hit adds weight.
SPAM_PATTERNS = {
    "asks for OTP / PIN": r"\b(otp|one time password|pin number|cvv)\b|ओटीपी",
    "KYC / account block threat": r"\bkyc\b|account (will be )?(blocked|suspended|closed)|केवायसी",
    "loan / credit offer": r"\b(pre-?approved|instant) (loan|credit)|personal loan offer|loan approved|लोन",
    "lottery / prize": r"\b(lottery|lucky draw|you have won|prize money|cash ?back offer)\b|इनाम|लॉटरी",
    "remote-access app": r"\b(anydesk|teamviewer|quick ?support|screen share)\b",
    "parcel / customs / police scare": r"\b(customs|parcel (is )?(seized|held)|cyber (crime|police)|digital arrest|cbi|ed officer)\b",
    "trading tips / guaranteed returns": r"\b(guaranteed (returns?|profit)|sure ?shot|stock tips?|premium (tips|group)|double your money)\b",
    "insurance / policy sales": r"\b(policy (bonus|maturity)|insurance (offer|plan))\b",
}
SPAM_RE = {k: re.compile(v, re.IGNORECASE) for k, v in SPAM_PATTERNS.items()}

# Commitments worth a to-do: "I will send", "please call back", "by tomorrow", "मी पाठवतो", "भेज दूंगा" ...
ACTION_RE = re.compile(
    r"(\b(i'?ll|i will|we will|we'?ll|let me|please|kindly|remind|don'?t forget|need to|have to|must|will send|"
    r"call (you )?back|send (me|you)|share|transfer|pay|book|schedule|meet|follow up)\b"
    r"|\b(tomorrow|today|tonight|monday|tuesday|wednesday|thursday|friday|saturday|sunday|next week|by \d)\b"
    r"|करेन|पाठवतो|पाठवते|उद्या|कल|भेज|कर दूंगा|कर दूँगा|याद)",
    re.IGNORECASE)


def looks_like_number(contact: str) -> bool:
    return bool(re.fullmatch(r"[+\d][\d\s\-()]{6,}", (contact or "").strip()))


def spam_signals(transcript: str, duration_s: float, contact: str, prior_calls: int, marked_spam: bool) -> tuple[float, list[str]]:
    reasons = [name for name, rx in SPAM_RE.items() if rx.search(transcript or "")]
    score = min(1.0, 0.3 * len(reasons))
    is_number = looks_like_number(contact)
    digits = re.sub(r"\D", "", contact or "")
    if is_number and (digits.startswith("140") or digits.startswith("91140")):
        score += 0.4
        reasons.append("140-series number (TRAI telemarketing range)")
    if is_number and prior_calls <= 1:
        score += 0.15
        reasons.append("unknown number (not a saved contact)")
    if 0 < duration_s < 20 and is_number:
        score += 0.1
        reasons.append("very short call")
    if marked_spam:
        score, reasons = 1.0, ["you marked this caller as spam", *reasons]
    return round(min(score, 1.0), 2), reasons


def _sentences(text: str) -> list[str]:
    return [s.strip() for s in re.split(r"(?<=[.!?।])\s+|\n+", text or "") if len(s.strip()) > 3]


def action_items(text: str, limit: int = 8) -> list[str]:
    seen, out = set(), []
    for s in _sentences(text):
        if ACTION_RE.search(s) and s.lower() not in seen:
            seen.add(s.lower())
            out.append(s[:200])
        if len(out) >= limit:
            break
    return out


def extractive_summary(text: str, max_sentences: int = 3) -> str:
    """Offline fallback: score sentences by how many frequent content words they carry."""
    sents = _sentences(text)
    if len(sents) <= max_sentences:
        return " ".join(sents)
    words = re.findall(r"[\wऀ-ॿ]{4,}", text.lower())
    freq: dict[str, int] = {}
    for w in words:
        freq[w] = freq.get(w, 0) + 1
    scored = sorted(range(len(sents)), key=lambda i: -sum(freq.get(w, 0) for w in
                    re.findall(r"[\wऀ-ॿ]{4,}", sents[i].lower())) / (1 + len(sents[i]) / 80))
    keep = sorted(scored[:max_sentences])
    return " ".join(sents[i] for i in keep)


LANG_NAMES = {"en": "English", "hi": "Hindi", "mr": "Marathi", "hinglish": "Hinglish"}

PROMPT = """You summarise a recorded phone call for its owner, who reads English first. The transcript may mix
English, Hindi and Marathi (Hinglish is Hindi and English mixed, often in Roman script). Detected language: {language}.
Reply with JSON only:
{{"summary": "<2-3 sentences in English>",
  "summary_local": "<the same 2-3 sentences in {local}, or empty string if the call was in English>",
  "action_items": ["<short to-do in English>", ...],
  "caller_intent": "<one of: personal, business, sales, spam, fraud, delivery, bank, other>"}}
For Hindi or Marathi write summary_local in Devanagari; for Hinglish write it in Roman script.
Only list things someone agreed or was asked to do. No other text.

Transcript:
{transcript}"""


def llm_summary(transcript: str, url: str, model: str, language: str = "en", timeout: int = 600) -> dict | None:
    local = LANG_NAMES.get(language, "English")
    body = json.dumps({"model": model, "prompt": PROMPT.format(transcript=transcript[:12000], language=local,
                                                               local=local),
                       "stream": False, "format": "json",
                       "options": {"temperature": 0.2, "num_ctx": 8192}}).encode()
    req = urllib.request.Request(url.rstrip("/") + "/api/generate", data=body,
                                 headers={"Content-Type": "application/json"})
    if not req.full_url.startswith(("http://", "https://")):
        raise ValueError("OLLAMA_URL must be http(s)")
    # Scheme checked above; the URL is the internal Ollama container from the operator's own config.
    with urllib.request.urlopen(req, timeout=timeout) as r:  # nosec B310
        out = json.loads(json.loads(r.read())["response"])
    summary = str(out.get("summary", "")).strip()
    if not summary:
        return None
    return {"summary": summary,
            "summary_local": "" if language == "en" else str(out.get("summary_local", "")).strip(),
            "actions": [str(x).strip() for x in out.get("action_items", []) if str(x).strip()][:10],
            "intent": str(out.get("caller_intent", "")).strip().lower()[:20]}


def summarize(transcript: str, language: str = "en") -> dict:
    """Returns {summary (English), summary_local (call language, '' for English), actions, intent, engine}."""
    empty = {"summary": "", "summary_local": "", "actions": [], "intent": "", "engine": "none"}
    if not (transcript or "").strip():
        return empty
    url, model = os.environ.get("OLLAMA_URL", ""), os.environ.get("OLLAMA_MODEL", "qwen2.5:3b")
    if url:
        try:
            got = llm_summary(transcript, url, model, language)
            if got:
                return {**got, "engine": f"ollama:{model}"}
        except Exception as e:  # model down or slow: never lose the transcript over it
            log.warning("LLM summary failed, using offline summary: %s", e)
    # Offline: the extract is in the call's own words, so it doubles as the local-language summary.
    ext = extractive_summary(transcript)
    return {"summary": ext, "summary_local": "", "actions": action_items(transcript), "intent": "",
            "engine": "extractive"}


# ---------- language: English primary, Hindi, Marathi, Hinglish ----------
DEVANAGARI = re.compile(r"[\u0900-\u097F]")
LATIN = re.compile(r"[A-Za-z]")
# Common Roman-script Hindi words: their presence in "English" text means Hinglish.
HINGLISH_WORDS = re.compile(r"\b(haan|nahi|nahin|kya|kyun|hai|hain|tha|thi|mein|main|aap|tum|kal|abhi|accha|acha|theek|"
                            r"thik|bhai|yaar|matlab|karo|karna|karunga|karenge|bolo|batao|paisa|paise|wala|wali|ji)\b",
                            re.IGNORECASE)


def pick_language(probs: dict[str, float], allowed: tuple[str, ...] = ("en", "hi", "mr")) -> str:
    """Whisper's language probabilities -> one of allowed, or 'hinglish' when English and Hindi are both strong.

    Restricting to the languages actually spoken stops Whisper drifting to Urdu/Nepali/Bengali on Indian accents.
    """
    p = {k: probs.get(k, 0.0) for k in allowed}
    total = sum(p.values())
    if total <= 0:
        return allowed[0]
    p = {k: v / total for k, v in p.items()}
    if "en" in p and "hi" in p and p["en"] >= 0.2 and p["hi"] >= 0.2:
        return "hinglish"
    return max(p, key=p.get)


def label_language(language: str, transcript: str) -> str:
    """Refine after transcription: mixed scripts or Roman Hindi words make a call Hinglish."""
    if language not in ("en", "hi"):
        return language
    dev, lat = len(DEVANAGARI.findall(transcript or "")), len(LATIN.findall(transcript or ""))
    if dev + lat == 0:
        return language
    share = dev / (dev + lat)
    if 0.15 <= share <= 0.85 or (language == "hi" and share < 0.15):   # mixed, or Hindi in Roman script
        return "hinglish"
    if language == "en" and len(HINGLISH_WORDS.findall(transcript)) >= 3:
        return "hinglish"
    return language
