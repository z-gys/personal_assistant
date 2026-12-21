#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export ASSISTANT_IMAGE=${1:?Pass a locally built bot image}
source deploy/test/environment.sh
STAND_DIR=$(mktemp -d)
export STAND_DIR
project=pa-test-$(basename "$STAND_DIR" | tr '[:upper:]' '[:lower:]' | tr -dc 'a-z0-9')
touch "$STAND_DIR/empty.env"
compose() {
    docker compose --env-file "$STAND_DIR/empty.env" -p "$project" -f compose.yaml -f deploy/test/compose.yaml "$@"
}
cleanup() {
    compose down --volumes --timeout 5 >/dev/null
    docker volume rm "$vault" >/dev/null
    rm -rf "$STAND_DIR"
}
mkdir "$STAND_DIR"/{control,tls}
# Use a native Linux directory even on Docker Desktop. Shared macOS
# folders can grant the desktop user's access to every container UID.
vault=$(docker volume create)
OBSIDIAN_DIR=$(docker volume inspect -f '{{.Mountpoint}}' "$vault")
export OBSIDIAN_DIR
trap cleanup EXIT
docker run --rm --network none --user 0:0 --entrypoint sh -v "$vault:/vault" "$ASSISTANT_IMAGE" -ec '
    mkdir -p /vault/Работа/Встречи/raw
    chown -R 10001:10001 /vault
    chmod -R 2770 /vault'

# A one-use certificate, trusted only in the isolated test container.
cat > "$STAND_DIR/tls/openssl.cnf" <<'CONFIG'
[req]
distinguished_name = dn
x509_extensions = names
prompt = no
[dn]
CN = api.telegram.org
[names]
subjectAltName = DNS:api.telegram.org,DNS:llama.test
CONFIG
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -config "$STAND_DIR/tls/openssl.cnf" \
    -keyout "$STAND_DIR/tls/key.pem" -out "$STAND_DIR/tls/cert.pem" 2>"$STAND_DIR/key.log"
keytool -importcert -noprompt -file "$STAND_DIR/tls/cert.pem" -storetype JKS \
    -keystore "$STAND_DIR/test.jks" -storepass changeit
chmod 644 "$STAND_DIR/test.jks"

wait_for() {
    local timeout=$((SECONDS + 90))
    until "$@"; do
        if [[ -f "$STAND_DIR/control/failed" ]]; then
            cat "$STAND_DIR/control/failed" >&2
            exit 1
        fi
        if (( SECONDS > timeout )); then
            echo "Timeout waiting for $*" >&2
            compose ps -a >&2
            exit 1
        fi
        sleep 1
    done
}
check_log() {
    docker logs "$1" > "$STAND_DIR/bot.log" 2>&1
    if grep -Eq 'STAND_CANARY|TASK_CANARY|проверю смету|Проверка сметы|Анна проверит|Бюджет|stand@example.invalid' "$STAND_DIR/bot.log"; then
        echo 'A synthetic secret or private data appeared in the log' >&2
        exit 1
    fi
}
restarted() {
    [[ $(docker inspect -f '{{.RestartCount}} {{.State.Running}}' "$bot") == "1 true" ]] &&
        [[ $(docker logs "$bot" 2>&1 | grep -c 'Опрос Telegram запущен') -ge 2 ]]
}

compose up -d fixture
wait_for test -f "$STAND_DIR/control/ready"
compose up -d bot
bot=$(compose ps -q bot)
touch "$STAND_DIR/control/add"
wait_for test -f "$STAND_DIR/control/added"
# Kill the JVM, leaving Docker's init process to report the crash.
docker exec "$bot" sh -ec '
    test "$(id -u)" = 10001
    for pid in $(cat /proc/1/task/1/children); do
        if [ "$(cat "/proc/$pid/comm")" = java ]; then
            kill -KILL "$pid"
            exit 0
        fi
    done
    exit 1'
wait_for restarted
check_log "$bot"
echo "Automatic restart verified"
compose up -d --force-recreate bot
new_bot=$(compose ps -q bot)
[[ -n "$new_bot" && "$new_bot" != "$bot" ]]

sync_user() { docker exec -u 10002:10001 "$new_bot" sh -ec "$1"; }
sync_user 'umask 0007
    test ! -x /state
    test ! -r /state/personal-assistant.sqlite3
    echo "Анна: Я проверю смету." > "/vault/Работа/Встречи/raw/2026-12-01 10-00 Бюджет.md"'
meeting_ready() {
    sync_user 'grep -q "Анна проверит смету" "/vault/Работа/Встречи/2026-12-01 10-00 Бюджет.md" 2>/dev/null'
}
wait_for meeting_ready
touch "$STAND_DIR/control/summary"
wait_for test -f "$STAND_DIR/control/passed"
docker exec "$new_bot" sh -ec 'test -s /state/personal-assistant.sqlite3 && test -w /state/personal-assistant.sqlite3'
docker exec -u 10003:10003 "$new_bot" sh -ec '
    test ! -x /state
    test ! -x /vault
    test ! -w /vault
    test ! -r "/vault/Работа/Встречи/2026-12-01 10-00 Бюджет.md"'
check_log "$new_bot"
echo "Persistence, file access, meeting import, /summary, completion and log checks passed"
