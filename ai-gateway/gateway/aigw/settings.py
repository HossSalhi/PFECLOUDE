"""Passerelle IA HELIOS : seul composant qui détient la clé Groq et qui parle à Internet.

Tout est lu dans l'environnement. Aucun secret n'est stocké dans le dépôt.
"""
import os

SECRET_KEY = os.environ.get("DJANGO_SECRET_KEY", "dev-only-not-for-production")
DEBUG = os.environ.get("DJANGO_DEBUG", "0") == "1"
ALLOWED_HOSTS = [h for h in os.environ.get("ALLOWED_HOSTS", "localhost,127.0.0.1").split(",") if h]

INSTALLED_APPS = []
MIDDLEWARE = []
ROOT_URLCONF = "aigw.urls"
USE_TZ = True
DEFAULT_AUTO_FIELD = "django.db.models.BigAutoField"

# --- Passerelle ---
GATEWAY_TOKEN = os.environ.get("GATEWAY_TOKEN", "")          # secret partagé avec le backend
GROQ_API_KEY = os.environ.get("GROQ_API_KEY", "")            # JAMAIS exposée au backend ni au navigateur
GROQ_URL = os.environ.get("GROQ_URL", "https://api.groq.com/openai/v1/chat/completions")
ALLOWED_MODELS = [m for m in os.environ.get("ALLOWED_MODELS", "openai/gpt-oss-20b").split(",") if m]
UPSTREAM_TIMEOUT_S = float(os.environ.get("UPSTREAM_TIMEOUT_S", "20"))
MAX_INPUT_CHARS = int(os.environ.get("MAX_INPUT_CHARS", "12000"))
MAX_OUTPUT_TOKENS = int(os.environ.get("MAX_OUTPUT_TOKENS", "800"))
# Noms à pseudonymiser avant l'envoi (en plus des nœuds k8s-*, pods et domaines internes détectés par motif).
# Termes par défaut + termes ajoutés par le secret du cluster (SENSITIVE_TERMS, séparés par des virgules).
_DEFAULT_TERMS = ["helios", "orange", "esprit", "pfe"]
_EXTRA_TERMS = [t.strip() for t in os.environ.get("SENSITIVE_TERMS", "").split(",") if t.strip()]
SENSITIVE_TERMS = list(dict.fromkeys(_DEFAULT_TERMS + _EXTRA_TERMS))
# Mode strict : refuser (422) toute demande où un secret a été détecté, au lieu de le masquer et d'envoyer le reste.
BLOCK_ON_SECRETS = os.environ.get("BLOCK_ON_SECRETS", "0") == "1"
RATE_LIMIT_PER_MIN =int(os.environ.get("RATE_LIMIT_PER_MIN", "30"))

LOGGING = {
    "version": 1,
    "disable_existing_loggers": False,
    "handlers": {"console": {"class": "logging.StreamHandler"}},
    "loggers": {"aigw.audit": {"handlers": ["console"], "level": "INFO"}},
}
