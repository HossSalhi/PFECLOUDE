"""Masquage des données sensibles AVANT tout envoi à un service externe.

Défense en profondeur : le backend remplace déjà les noms par des alias ; la passerelle masque en plus ce qui
ressemble à un secret ou à une donnée personnelle, même si un appelant l'a laissé passer.
"""
import re

_RULES = [
    ("jwt", re.compile(r"eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}")),
    ("bearer", re.compile(r"(?i)\bbearer\s+[A-Za-z0-9._~+/=-]{12,}")),
    ("private_key", re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", re.S)),
    ("secret_kv", re.compile(r"(?i)\b(password|passwd|pwd|secret|token|api[_-]?key|apikey)\b(\s*[:=]\s*)(\"[^\"]*\"|'[^']*'|\S+)")),
    ("email", re.compile(r"\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b")),
    ("ipv4", re.compile(r"\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\b")),
    ("long_secret", re.compile(r"\b(?:[A-Za-z0-9+/_-]{32,}={0,2})\b")),
]


def redact(text: str):
    """Retourne (texte masqué, {règle: nombre de remplacements})."""
    counts = {}
    for name, pattern in _RULES:
        if name == "secret_kv":
            text, n = pattern.subn(lambda m: f"{m.group(1)}{m.group(2)}[MASQUE]", text)
        else:
            text, n = pattern.subn(f"[{name.upper()}]", text)
        if n:
            counts[name] = n
    return text, counts
