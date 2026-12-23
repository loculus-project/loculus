#!/usr/bin/env bash
# Renders the chart and exercises the dev-store sync script.
# The ephemeral stand-ins lose their data when recreated. These checks lock in
# the recovery wired up for that case (issue 8127).
set -euo pipefail

repository_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
chart="$repository_root/kubernetes/loculus"
sync_script="$chart/scripts/dev-store-sync.sh"
realm_script="$chart/scripts/keycloak-realm-watch.sh"

fail() {
  echo "$1" >&2
  exit 1
}

render() {
  helm template loculus "$chart" -f "$chart/values.yaml" "$@"
}

assert_contains() {
  local haystack=$1
  local needle=$2
  local message=$3
  if [[ "$haystack" != *"$needle"* ]]; then
    fail "$message"
  fi
}

assert_not_contains() {
  local haystack=$1
  local needle=$2
  local message=$3
  if [[ "$haystack" == *"$needle"* ]]; then
    fail "$message"
  fi
}

document() {
  local rendered=$1
  local source=$2
  # A template can render several documents. Keep every document from that file.
  awk -v source="$source" '
    $0 == "---" { capture = 0; next }
    $0 == "# Source: loculus/templates/" source { capture = 1; next }
    capture { print }
  ' <<<"$rendered"
}

# --- dev-store sync script ---

sync_once() {
  local state=$1
  local ps_file=$2
  local kill_log=$3
  DEV_STORE_SYNC_DIR="$state" \
    DEV_STORE_SYNC_PS="$ps_file" \
    DEV_STORE_SYNC_KILL_LOG="$kill_log" \
    DEV_STORE_SYNC_ONCE=1 \
    /bin/sh "$sync_script"
}

ps_table() {
  local file=$1
  shift
  {
    echo "PID PPID COMMAND"
    printf '%s\n' "$@"
  } > "$file"
}

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

ps_table "$tmp/ps" "10 1 postgres" "11 10 postgres" "20 1 minio"
sync_once "$tmp/state" "$tmp/ps" "$tmp/kills"
[[ "$(cat "$tmp/state/adopted-postgres")" == "10" ]] || fail "did not adopt the main postgres pid"
[[ "$(cat "$tmp/state/adopted-minio")" == "20" ]] || fail "did not adopt the main minio pid"
[[ ! -s "$tmp/kills" ]] || fail "adopted a stable pair by killing one of them"

# A postgres worker is not the container's main process.
ps_table "$tmp/ps" "11 10 postgres"
sync_once "$tmp/state-workers" "$tmp/ps" "$tmp/kills-workers"
[[ ! -f "$tmp/state-workers/adopted-postgres" ]] || fail "adopted a postgres worker as the main process"

# Only the database container changed: signal MinIO, and do not adopt the half-restarted pair.
ps_table "$tmp/ps" "12 1 postgres" "20 1 minio"
sync_once "$tmp/state" "$tmp/ps" "$tmp/kills"
[[ "$(cat "$tmp/kills")" == "20" ]] || fail "did not restart MinIO after the database container changed"
[[ "$(cat "$tmp/state/adopted-postgres")" == "10" ]] || fail "adopted a new database pid before MinIO restarted"

# Both containers are gone. Do not signal anyone, and keep the previous pids.
: > "$tmp/kills"
ps_table "$tmp/ps"
sync_once "$tmp/state" "$tmp/ps" "$tmp/kills"
[[ ! -s "$tmp/kills" ]] || fail "signalled a process while both stores were already gone"
[[ "$(cat "$tmp/state/adopted-postgres")" == "10" ]] || fail "forgot the database pid while both stores were down"

# The new database is up and MinIO is not yet. Still do not signal the new database.
ps_table "$tmp/ps" "12 1 postgres"
sync_once "$tmp/state" "$tmp/ps" "$tmp/kills"
[[ ! -s "$tmp/kills" ]] || fail "restarted the new database while waiting for MinIO"

# Both new pids are adopted together, with no further signal.
ps_table "$tmp/ps" "12 1 postgres" "21 1 minio"
sync_once "$tmp/state" "$tmp/ps" "$tmp/kills"
[[ ! -s "$tmp/kills" ]] || fail "signalled a process while adopting the restarted pair"
[[ "$(cat "$tmp/state/adopted-postgres")" == "12" ]] || fail "did not adopt the restarted database"
[[ "$(cat "$tmp/state/adopted-minio")" == "21" ]] || fail "did not adopt the restarted MinIO"

# A later stable observation does nothing.
sync_once "$tmp/state" "$tmp/ps" "$tmp/kills"
[[ ! -s "$tmp/kills" ]] || fail "signalled a process that was already adopted"

# MinIO dying alone restarts the database.
ps_table "$tmp/ps" "12 1 postgres" "22 1 minio"
sync_once "$tmp/state" "$tmp/ps" "$tmp/kills"
[[ "$(cat "$tmp/kills")" == "12" ]] || fail "did not restart the database after MinIO changed"

# --- realm watch script ---

realm_status() {
  local fixture=$1
  local passes=$2
  local status_file=$3
  KEYCLOAK_REALM_FIXTURE="$fixture" \
    KEYCLOAK_REALM_STATUS_FILE="$status_file" \
    KEYCLOAK_REALM_PASSES="$passes" \
    /bin/bash "$realm_script"
}

cat > "$tmp/realm-ok" <<'EOF'
psql_status=0
psql_output=1
health=up
EOF
realm_status "$tmp/realm-ok" 1 "$tmp/realm-status"
[[ "$(cat "$tmp/realm-status")" == "ok" ]] || fail "realm present and Keycloak ready did not report ok"

cat > "$tmp/realm-missing" <<'EOF'
psql_status=2
psql_output='ERROR:  relation "realm" does not exist'
health=up
EOF
realm_status "$tmp/realm-missing" 1 "$tmp/realm-status"
[[ "$(cat "$tmp/realm-status")" == "down" ]] || fail "missing realm did not fail the check while Keycloak was ready"

cat > "$tmp/realm-unknown" <<'EOF'
psql_status=2
psql_output='connection refused'
health=up
EOF
rm -f "$tmp/realm-status-kept"
printf 'ok\n' > "$tmp/realm-status-kept"
realm_status "$tmp/realm-unknown" 1 "$tmp/realm-status-kept"
[[ "$(cat "$tmp/realm-status-kept")" == "ok" ]] || fail "an unreachable database cleared a previously good realm"

cat > "$tmp/realm-health-down" <<'EOF'
psql_status=0
psql_output=1
health=down
EOF
rm -f "$tmp/realm-status-health"
realm_status "$tmp/realm-health-down" 1 "$tmp/realm-status-health"
[[ ! -f "$tmp/realm-status-health" ]] || fail "a single failed health check restarted Keycloak"
realm_status "$tmp/realm-health-down" 2 "$tmp/realm-status-health"
[[ "$(cat "$tmp/realm-status-health")" == "down" ]] || fail "Keycloak staying unhealthy did not fail the check"

# --- chart rendering ---

ephemeral=$(render)
ephemeral_backend=$(document "$ephemeral" "loculus-backend.yaml")
ephemeral_database=$(document "$ephemeral" "loculus-database-standin.yaml")
ephemeral_minio=$(document "$ephemeral" "minio-deployment.yaml")
ephemeral_minio_service=$(document "$ephemeral" "minio-service.yaml")
ephemeral_keycloak=$(document "$ephemeral" "keycloak-deployment.yaml")

assert_contains "$ephemeral_backend" "loculus.health.restart-on-empty-schema=true" \
  "ephemeral backend did not enable the empty-schema liveness check"
assert_contains "$ephemeral_backend" "liveness.include=livenessState,ephemeralSchema" \
  "ephemeral backend liveness group does not include ephemeralSchema"
assert_contains "$ephemeral_database" "shareProcessNamespace: true" \
  "ephemeral database and MinIO are not in one pod"
assert_contains "$ephemeral_database" "name: dev-store-sync" \
  "ephemeral database pod is missing the store sync process"
assert_contains "$ephemeral_database" "name: minio" \
  "ephemeral database pod is missing the MinIO container"
assert_not_contains "$ephemeral_minio" "kind: Deployment" \
  "ephemeral chart still rendered a separate MinIO deployment"
assert_contains "$ephemeral_minio_service" "component: database" \
  "MinIO service does not select the shared database pod"
assert_contains "$ephemeral_keycloak" "name: realm-watch" \
  "ephemeral Keycloak is missing the realm check"
assert_contains "$ephemeral_keycloak" 'read -r status < /realm-health/status' \
  "ephemeral Keycloak liveness does not read the realm status"

persistent=$(render --set developmentDatabasePersistence=true)
persistent_backend=$(document "$persistent" "loculus-backend.yaml")
persistent_database=$(document "$persistent" "loculus-database-standin.yaml")
persistent_minio=$(document "$persistent" "minio-deployment.yaml")
persistent_minio_service=$(document "$persistent" "minio-service.yaml")
persistent_keycloak=$(document "$persistent" "keycloak-deployment.yaml")

assert_not_contains "$persistent_backend" "restart-on-empty-schema" \
  "persistent backend enables the empty-schema restart"
assert_not_contains "$persistent_database" "name: minio" \
  "persistent database pod still runs MinIO"
assert_not_contains "$persistent_database" "shareProcessNamespace" \
  "persistent database pod shares a process namespace"
assert_contains "$persistent_minio" "kind: Deployment" \
  "persistent chart did not render the MinIO deployment"
assert_contains "$persistent_minio_service" "component: minio" \
  "persistent MinIO service does not select the MinIO pod"
assert_not_contains "$persistent_keycloak" "realm-watch" \
  "persistent Keycloak runs the realm-watch sidecar"
assert_contains "$persistent_keycloak" "path: /health/ready" \
  "persistent Keycloak liveness is no longer the health endpoint"

standalone_minio=$(render --set runDevelopmentMainDatabase=false)
standalone_minio_deployment=$(document "$standalone_minio" "minio-deployment.yaml")
standalone_backend=$(document "$standalone_minio" "loculus-backend.yaml")
assert_contains "$standalone_minio_deployment" "kind: Deployment" \
  "MinIO deployment was dropped when the dev database is not running"
assert_not_contains "$standalone_backend" "restart-on-empty-schema" \
  "backend watches for an empty schema without the dev database"

echo "Ephemeral dev recovery checks passed."
