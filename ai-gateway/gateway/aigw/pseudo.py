"""Pseudonymisation : remplace les NOMS (machines, pods, domaines internes, termes sensibles) par des alias avant
l'envoi à Groq, puis les restitue dans la réponse. Complète `redact` (secrets) : ici ce sont des identifiants
qui ne ressemblent à aucun secret mais révèlent l'infrastructure.

Le tableau de correspondance vit le temps d'une requête et n'est jamais journalisé ni envoyé.
"""
import re

# Nœuds du laboratoire, pods générés par Kubernetes (nom-hash-suffixe) et domaines internes.
_NODE = re.compile(r"\bk8s-[a-z0-9-]+\b", re.I)
_POD = re.compile(r"\b[a-z][a-z0-9]*(?:-[a-z0-9]+)*-[a-f0-9]{8,10}-[a-z0-9]{5}\b")
_FQDN = re.compile(r"\b(?:[a-z0-9-]+\.)+(?:local|svc|internal|lan|tn|org|com|net|io)\b", re.I)


def _terms_pattern(terms):
    terms = sorted({t.strip() for t in terms if t and t.strip()}, key=len, reverse=True)
    if not terms:
        return None
    return re.compile(r"(?<![A-Za-z0-9])(?:" + "|".join(re.escape(t) for t in terms) + r")(?![A-Za-z0-9])", re.I)


class Pseudonymizer:
    """Un alias stable par valeur pour toute la durée d'une requête (même nom => même alias dans tous les messages)."""

    def __init__(self, terms=()):
        self._patterns = [p for p in (_NODE, _POD, _FQDN, _terms_pattern(terms)) if p is not None]
        self._alias_of = {}
        self._original_of = {}

    def _alias(self, original: str) -> str:
        key = original.lower()
        if key not in self._alias_of:
            alias = f"ENT_{len(self._alias_of) + 1}"
            self._alias_of[key] = alias
            self._original_of[alias] = original
        return self._alias_of[key]

    def apply(self, text: str) -> str:
        for pattern in self._patterns:
            text = pattern.sub(lambda m: self._alias(m.group(0)), text)
        return text

    def restore(self, text: str) -> str:
        # Les alias les plus longs d'abord : ENT_10 ne doit pas être entamé par ENT_1.
        for alias in sorted(self._original_of, key=len, reverse=True):
            text = re.sub(r"(?<![A-Za-z0-9_])" + re.escape(alias) + r"(?![A-Za-z0-9_])", lambda m, a=alias: self._original_of[a], text)
        return text

    @property
    def count(self) -> int:
        return len(self._alias_of)
