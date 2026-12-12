# Passerelle IA (Django) — sécurité des données avant Groq

Le backend n'appelle plus Groq directement : il appelle cette passerelle, **seule** à détenir la clé Groq et à sortir vers Internet.

```
navigateur -> backend Spring Boot -> passerelle Django -> api.groq.com
                 (jeton passerelle)     (clé Groq, masquage, audit)
```

## Ce que la passerelle apporte
- **Isolation de la clé** : `GROQ_API_KEY` n'existe que dans ce composant ; le backend ne la connaît plus.
- **Masquage** avant l'envoi : JWT, `Bearer`, clés privées, `password=`/`token=`/`api_key=`, e-mails, adresses IPv4, longues chaînes secrètes.
- **Pseudonymisation** des noms avant l'envoi : nœuds `k8s-*`, pods générés, domaines internes et termes de `SENSITIVE_TERMS`
  (défaut : `helios,orange,esprit,pfe`) sont remplacés par des alias `ENT_n`, puis **restitués** dans la réponse.
- **Mode strict** (`BLOCK_ON_SECRETS=1`) : une demande contenant un secret détecté est refusée (422) au lieu d'être masquée.
- **Liste blanche de modèles**, plafond de sortie (`MAX_OUTPUT_TOKENS`), taille d'entrée limitée, limite d'appels par minute et par appelant.
- **Audit** : empreinte, tailles, compteurs de masquage, latence. Jamais le contenu ni la clé.
- **Fermée par défaut** : sans `GATEWAY_TOKEN` configuré, toute requête est refusée (401).

## Limites (à dire honnêtement)
- Un nom qui ne ressemble à aucun motif et ne figure pas dans `SENSITIVE_TERMS` part tel quel ; la liste est à compléter.
- Le masquage est heuristique : il réduit le risque, il ne le supprime pas. Les données masquées restent envoyées à un tiers (Groq).
- Un saut réseau de plus et un composant de plus à exploiter ; **non déployé** à ce jour.
- La limite d'appels est en mémoire (par processus) : avec plusieurs répliques, chacune a la sienne.

## Variables d'environnement
`GROQ_API_KEY`, `GATEWAY_TOKEN`, `DJANGO_SECRET_KEY`, `ALLOWED_HOSTS`, `ALLOWED_MODELS` (défaut `openai/gpt-oss-20b`),
`MAX_INPUT_CHARS`, `MAX_OUTPUT_TOKENS`, `RATE_LIMIT_PER_MIN`, `UPSTREAM_TIMEOUT_S`.

## Essai local
```
pip install -r requirements.txt
cd gateway
python manage.py test                      # 11 tests, sans réseau
GROQ_API_KEY=... GATEWAY_TOKEN=... gunicorn aigw.wsgi   # (ajouter wsgi.py si besoin de gunicorn)
curl -X POST localhost:8000/v1/complete -H "X-Gateway-Token: ..." -H "Content-Type: application/json" \
     -d '{"question":"Explique CrashLoopBackOff"}'
```
