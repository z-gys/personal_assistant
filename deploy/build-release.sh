#!/usr/bin/env bash
# Run after ./mvnw clean verify. No registry or deployment credentials needed.
set -euo pipefail
cd "$(dirname "$0")/.."
out=${1:?Pass a new output directory}
if [[ -e "$out" ]]; then
    echo "Use a fresh release directory" >&2
    exit 1
fi
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
ASSISTANT_IMAGE="personal-assistant:build-$(openssl rand -hex 12)"
export ASSISTANT_IMAGE
docker build --provenance=false -t "$ASSISTANT_IMAGE" .
image_id=$(docker image inspect -f '{{.Id}}' "$ASSISTANT_IMAGE")
cp compose.yaml "$stage/"
printf '%s\n' "$ASSISTANT_IMAGE" > "$stage/image.ref"
(
    source deploy/test/environment.sh
    export OBSIDIAN_DIR=/srv/assistant/vault
    touch "$stage/empty.env"
    compose=(docker compose --env-file "$stage/empty.env" -p personal-assistant -f "$stage/compose.yaml")
    "${compose[@]}" config --quiet
    "${compose[@]}" config --format json | python3 -B deploy/policy.py compose "$ASSISTANT_IMAGE"
)
./deploy/verify-compose.sh "$ASSISTANT_IMAGE"

# Scan the very same archive that will be shipped. No Docker socket in the scanner.
docker image save --output "$stage/bot.tar" "$ASSISTANT_IMAGE"
[[ $(docker image inspect -f '{{.Id}}' "$ASSISTANT_IMAGE") == "$image_id" ]]
cache=${TRIVY_CACHE_DIR:-"$stage/cache"}
mkdir -p "$cache"
docker run --rm --user "$(id -u):$(id -g)" -e HOME=/tmp \
    -v "$stage/bot.tar:/bot.tar:ro" -v "$cache:/cache" \
    aquasec/trivy:0.77.0@sha256:6c905f47039ccead7e05e9c452b9a880e02d5a410d7eb6b70fa71fd9f7f54a36 \
    image --cache-dir /cache --offline-scan --scanners vuln --pkg-types os,library --list-all-pkgs \
    --no-progress --timeout 15m --format json --input /bot.tar > "$stage/scan.json"
python3 -B deploy/policy.py trivy "$ASSISTANT_IMAGE" < "$stage/scan.json"

tar -cf "$stage/assistant.tar" -C "$stage" bot.tar compose.yaml image.ref
mkdir "$out"
mv "$stage/assistant.tar" "$out/"
shasum -a 256 "$out/assistant.tar"
