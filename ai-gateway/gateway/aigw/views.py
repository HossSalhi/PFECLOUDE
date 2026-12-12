import hashlib
import hmac
import json
import logging
import re
import time
import urllib.error
import urllib.request
from collections import defaultdict, deque

from django.conf import settings
from django.http import JsonResponse
from django.views.decorators.csrf import csrf_exempt
from django.views.decorators.http import require_GET, require_POST

from .pseudo import Pseudonymizer
from .redact import redact

# Règles dont la détection signifie qu'un vrai secret allait partir : en mode strict, la demande est refusée.
_SECRET_RULES = {"jwt", "bearer", "private_key", "secret_kv", "long_secret"}


def _refused_secrets(counts: dict) -> list:
    if not settings.BLOCK_ON_SECRETS:
        return []
    return sorted(k for k in counts if k in _SECRET_RULES)

audit = logging.getLogger("aigw.audit")
_calls = defaultdict(deque)


def _authorized(request) -> bool:
    expected = settings.GATEWAY_TOKEN
    given = request.headers.get("X-Gateway-Token", "")
    if not given:
        # Format OpenAI : « Authorization: Bearer <jeton> » (utilisé par le backend, qui parle ce format).
        auth = request.headers.get("Authorization", "")
        given = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
    # Passerelle sans jeton configuré = fermée (jamais ouverte par défaut).
    return bool(expected) and hmac.compare_digest(given.encode(), expected.encode())


def _rate_limited(caller: str) -> bool:
    now = time.monotonic()
    q = _calls[caller]
    while q and now - q[0] > 60:
        q.popleft()
    if len(q) >= settings.RATE_LIMIT_PER_MIN:
        return True
    q.append(now)
    return False


def _call_groq(model: str, messages: list, max_tokens: int) -> str:
    body = json.dumps({"model": model, "messages": messages, "max_tokens": max_tokens, "temperature": 0.2}).encode()
    req = urllib.request.Request(
        settings.GROQ_URL, data=body, method="POST",
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {settings.GROQ_API_KEY}",
                 "User-Agent": "helios-ai-gateway"})
    with urllib.request.urlopen(req, timeout=settings.UPSTREAM_TIMEOUT_S) as resp:
        data = json.load(resp)
    return data["choices"][0]["message"]["content"]


@require_GET
def healthz(request):
    return JsonResponse({"status": "ok", "groq_key_configured": bool(settings.GROQ_API_KEY)})


# CSRF désactivé volontairement : route appelée de serveur à serveur avec un jeton (X-Gateway-Token), jamais par un
# navigateur avec cookie de session ; aucun état de session n'est utilisé.
@csrf_exempt  # NOSONAR
@require_POST
def complete(request):
    if not _authorized(request):
        return JsonResponse({"error": "unauthorized"}, status=401)
    if not settings.GROQ_API_KEY:
        return JsonResponse({"error": "gateway not configured"}, status=503)
    # Valeur venant d'un en-tête : réduite à des caractères sûrs avant tout usage (anti injection de journal).
    caller = re.sub(r"[^A-Za-z0-9_.-]", "_", request.headers.get("X-Caller", "unknown"))[:64]
    if _rate_limited(caller):
        return JsonResponse({"error": "rate limit exceeded"}, status=429)
    try:
        payload = json.loads(request.body or b"{}")
        system = str(payload.get("system", ""))
        question = str(payload["question"])
        context = str(payload.get("context", ""))
    except (ValueError, KeyError):
        return JsonResponse({"error": "invalid request: 'question' is required"}, status=400)
    if len(system) + len(question) + len(context) > settings.MAX_INPUT_CHARS:
        return JsonResponse({"error": "input too large"}, status=413)

    # Le modèle est imposé par la passerelle : l'appelant ne choisit qu'à l'intérieur de la liste autorisée.
    model = payload.get("model") or settings.ALLOWED_MODELS[0]
    if model not in settings.ALLOWED_MODELS:
        return JsonResponse({"error": "model not allowed"}, status=400)
    max_tokens = min(int(payload.get("max_tokens", settings.MAX_OUTPUT_TOKENS)), settings.MAX_OUTPUT_TOKENS)

    clean_context, c1 = redact(context)
    clean_question, c2 = redact(question)
    clean_system, c3 = redact(system)
    counts = {k: c1.get(k, 0) + c2.get(k, 0) + c3.get(k, 0) for k in {*c1, *c2, *c3}}
    refused = _refused_secrets(counts)
    if refused:
        return JsonResponse({"error": "sensitive content detected", "rules": refused}, status=422)
    pseudo = Pseudonymizer(settings.SENSITIVE_TERMS)
    clean_context, clean_question, clean_system = (pseudo.apply(clean_context), pseudo.apply(clean_question),
                                                   pseudo.apply(clean_system))
    messages =([{"role": "system", "content": clean_system}] if clean_system else []) + [
        {"role": "user", "content": f"{clean_context}\n\n{clean_question}".strip()}]

    started = time.monotonic()
    status = "ok"
    try:
        answer = _call_groq(model, messages, max_tokens)
    except (urllib.error.URLError, TimeoutError, KeyError, ValueError, OSError):
        status = "upstream_error"
        answer = None
    # Journal d'audit : empreinte et compteurs seulement, JAMAIS le contenu ni la clé.
    audit.info(json.dumps({
        "caller": caller, "model": model, "status": status, "redactions": counts,
        "input_sha256": hashlib.sha256((clean_context + clean_question).encode()).hexdigest()[:16],
        "input_chars": len(clean_context) + len(clean_question),
        "latency_ms": int((time.monotonic() - started) * 1000)}))
    if answer is None:
        return JsonResponse({"error": "AI unavailable"}, status=503)
    return JsonResponse({"answer": pseudo.restore(answer), "redactions": counts})


def _post_groq(payload: dict) -> dict:
    """Envoie la charge utile (déjà masquée) à Groq et renvoie le JSON de la réponse."""
    req = urllib.request.Request(
        settings.GROQ_URL, data=json.dumps(payload).encode(), method="POST",
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {settings.GROQ_API_KEY}",
                 "User-Agent": "helios-ai-gateway"})
    with urllib.request.urlopen(req, timeout=settings.UPSTREAM_TIMEOUT_S) as resp:
        return json.load(resp)


@csrf_exempt  # NOSONAR  (serveur à serveur, jeton obligatoire : voir `complete`)
@require_POST
def chat_completions(request):
    """Point d'entrée au format OpenAI `chat/completions` : le backend n'a qu'à changer d'adresse et de jeton."""
    if not _authorized(request):
        return JsonResponse({"error": "unauthorized"}, status=401)
    if not settings.GROQ_API_KEY:
        return JsonResponse({"error": "gateway not configured"}, status=503)
    caller = re.sub(r"[^A-Za-z0-9_.-]", "_", request.headers.get("X-Caller", "backend"))[:64]
    if _rate_limited(caller):
        return JsonResponse({"error": "rate limit exceeded"}, status=429)
    try:
        payload = json.loads(request.body or b"{}")
        messages = payload["messages"]
        if not isinstance(messages, list) or not messages:
            raise ValueError("messages")
    except (ValueError, KeyError, TypeError):
        return JsonResponse({"error": "invalid request: 'messages' is required"}, status=400)
    if sum(len(str(m.get("content", ""))) for m in messages if isinstance(m, dict)) > settings.MAX_INPUT_CHARS:
        return JsonResponse({"error": "input too large"}, status=413)
    model = payload.get("model") or settings.ALLOWED_MODELS[0]
    if model not in settings.ALLOWED_MODELS:
        return JsonResponse({"error": "model not allowed"}, status=400)

    counts = {}
    clean = []
    pseudo = Pseudonymizer(settings.SENSITIVE_TERMS)
    for m in messages:
        if not isinstance(m, dict) or m.get("role") not in ("system", "user", "assistant"):
            return JsonResponse({"error": "invalid message"}, status=400)
        text, c = redact(str(m.get("content", "")))
        for k, v in c.items():
            counts[k] = counts.get(k, 0) + v
        clean.append({"role": m["role"], "content": pseudo.apply(text)})
    refused = _refused_secrets(counts)
    if refused:
        audit.info(json.dumps({"caller": caller, "status": "refused_secrets", "redactions": counts,
                               "endpoint": "chat_completions"}))
        return JsonResponse({"error": "sensitive content detected", "rules": refused}, status=422)

    # Liste blanche de paramètres transmis : le reste de la charge utile est ignoré.
    upstream = {"model": model, "messages": clean}
    for key in ("temperature", "reasoning_effort"):
        if key in payload:
            upstream[key] = payload[key]
    limit = payload.get("max_completion_tokens", payload.get("max_tokens", settings.MAX_OUTPUT_TOKENS))
    upstream["max_completion_tokens"] = min(int(limit), settings.MAX_OUTPUT_TOKENS)

    started = time.monotonic()
    status, code, data = "ok", 200, None
    try:
        data = _post_groq(upstream)
    except urllib.error.HTTPError as exc:
        status, code = f"upstream_http_{exc.code}", (429 if exc.code == 429 else 502)
    except (urllib.error.URLError, TimeoutError, KeyError, ValueError, OSError):
        status, code = "upstream_error", 503
    audit.info(json.dumps({
        "caller": caller, "model": model, "status": status, "redactions": counts, "endpoint": "chat_completions",
        "pseudonyms": pseudo.count,
        "input_sha256": hashlib.sha256(json.dumps(clean).encode()).hexdigest()[:16],
        "latency_ms": int((time.monotonic() - started) * 1000)}))
    if data is None:
        return JsonResponse({"error": "AI unavailable"}, status=code)
    # Les alias de noms sont remplacés par les vrais noms dans la réponse : seul le trajet vers Groq est pseudonymisé.
    for choice in data.get("choices", []):
        msg = choice.get("message") if isinstance(choice, dict) else None
        if isinstance(msg, dict) and isinstance(msg.get("content"), str):
            msg["content"] = pseudo.restore(msg["content"])
    return JsonResponse(data)
