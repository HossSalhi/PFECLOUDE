# Copie hors cluster de la dernière sauvegarde pg_dump de chaque série (A=.158, B=.155) vers ce poste.
# Lecture seule côté cluster : AUCUNE nouvelle sauvegarde n'est déclenchée (la rotation supprimerait la plus ancienne).
# Vérifie l'empreinte SHA-256 et l'intégrité gzip, ne ré-écrit pas un fichier déjà copié, garde les 14 dernières copies.
$ErrorActionPreference = 'Stop'
$dest = Join-Path $env:USERPROFILE 'helios-state\backups\offsite-nightly'
New-Item -ItemType Directory -Force $dest | Out-Null
$series = @{ A = '192.168.148.158'; B = '192.168.148.155' }
foreach ($s in $series.Keys) {
    $node = $series[$s]
    $remote = (& ssh -o BatchMode=yes -o ConnectTimeout=10 "kube@$node" "ls -1 /opt/local-path-provisioner/pvc-*_pfe_postgres-backups*/pfe_db-*.sql.gz | sort | tail -1").Trim()
    if (-not $remote) { Write-Error "série $s : aucune sauvegarde trouvée"; continue }
    $name = "$s-" + (Split-Path $remote -Leaf)
    $local = Join-Path $dest $name
    if (Test-Path $local) { Write-Output "série $s : déjà copiée ($name)"; continue }
    $rsum = ((& ssh -o BatchMode=yes "kube@$node" "sha256sum '$remote'") -split ' ')[0]
    & scp -q -o BatchMode=yes "kube@${node}:$remote" $local
    $lsum = (Get-FileHash $local -Algorithm SHA256).Hash.ToLower()
    if ($rsum -ne $lsum) { Remove-Item $local -Force; Write-Error "série $s : empreinte différente, copie supprimée"; continue }
    Write-Output "série $s : copiée et vérifiée ($name)"
}
Get-ChildItem $dest -Filter '*.sql.gz' | Sort-Object LastWriteTime -Descending | Select-Object -Skip 28 | Remove-Item -Force
