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


def spam_signals(transcript: str, duration_s: float, contact: str, prior_calls: int, marked_spam: bool) -> tuple[float, list[str]]:
    reasons = [name for name, rx in SPAM_RE.items() if rx.search(transcript or "")]
    score = min(1.0, 0.3 * len(reasons))
    looks_like_number = bool(re.fullmatch(r"[+\d][\d\s\-()]{6,}", (contact or "").strip()))
    if looks_like_number and prior_calls <= 1:
        score += 0.15
        reasons.append("unknown number (not a saved contact)")
    if 0 < duration_s < 20 and looks_like_number:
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


PROMPT = """You summarise a recorded phone call for its owner. The transcript may mix English, Hindi and Marathi.
Reply with JSON only: {{"summary": "<2-3 sentences in English>", "action_items": ["<short to-do>", ...]}}.
Only list things someone agreed or was asked to do. No other text.

Transcript:
{transcript}"""


def llm_summary(transcript: str, url: str, model: str, timeout: int = 300) -> tuple[str, list[str]] | None:
    body = json.dumps({"model": model, "prompt": PROMPT.format(transcript=transcript[:12000]), "stream": False,
                       "format": "json", "options": {"temperature": 0.2, "num_ctx": 8192}}).encode()
    req = urllib.request.Request(url.rstrip("/") + "/api/generate", data=body,
                                 headers={"Content-Type": "application/json"})
    if not req.full_url.startswith(("http://", "https://")):
        raise ValueError("OLLAMA_URL must be http(s)")
    # Scheme checked above; the URL is the internal Ollama container from the operator's own config.
    with urllib.request.urlopen(req, timeout=timeout) as r:  # nosec B310
        out = json.loads(json.loads(r.read())["response"])
    summary = str(out.get("summary", "")).strip()
    items = [str(x).strip() for x in out.get("action_items", []) if str(x).strip()][:10]
    return (summary, items) if summary else None


def summarize(transcript: str) -> tuple[str, list[str], str]:
    """Returns (summary, action_items, engine)."""
    if not (transcript or "").strip():
        return "", [], "none"
    url, model = os.environ.get("OLLAMA_URL", ""), os.environ.get("OLLAMA_MODEL", "qwen2.5:3b")
    if url:
        try:
            got = llm_summary(transcript, url, model)
            if got:
                return got[0], got[1], f"ollama:{model}"
        except Exception as e:  # model down or slow: never lose the transcript over it
            log.warning("LLM summary failed, using offline summary: %s", e)
    return extractive_summary(transcript), action_items(transcript), "extractive"
