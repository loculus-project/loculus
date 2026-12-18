#!/bin/bash
# Record whether Keycloak can serve the loculus realm.
#
# --import-realm runs only at process start. /health/ready stays up after the
# ephemeral Keycloak database is recreated, because Keycloak reconnects and
# reports the database as reachable while the realm row is gone. This file is
# what the Keycloak container's liveness probe reads: anything other than "ok"
# restarts Keycloak, and the new process imports the realm again.
#
# A database that is only unreachable leaves the previous answer in place, so a
# short outage does not by itself restart Keycloak. Two consecutive failed
# health checks do, matching the previous /health/ready liveness probe.

status_file=${KEYCLOAK_REALM_STATUS_FILE:-/realm-health/status}
health_streak=0

write_status() {
  printf '%s\n' "$1" > "${status_file}.tmp"
  chmod 644 "${status_file}.tmp" 2>/dev/null || true
  mv "${status_file}.tmp" "$status_file"
}

keycloak_ready() {
  local status_line
  exec 3<>/dev/tcp/127.0.0.1/8080 || return 1
  printf 'GET /health/ready HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n' >&3 || {
    exec 3<&-
    return 1
  }
  IFS= read -r -t 3 status_line <&3 || {
    exec 3<&-
    return 1
  }
  exec 3<&-
  case "$status_line" in
    "HTTP/"*" 200 "*) return 0 ;;
    *) return 1 ;;
  esac
}

observe() {
  local psql_status psql_output health realm
  if [ -n "${KEYCLOAK_REALM_FIXTURE:-}" ]; then
    psql_status=""
    psql_output=""
    health=""
    # Test double. The fixture assigns psql_status, psql_output, and health.
    # shellcheck disable=SC1090
    . "$KEYCLOAK_REALM_FIXTURE"
  else
    export PGCONNECT_TIMEOUT=3
    psql_output=$(psql -tAc "SELECT 1 FROM realm WHERE name = 'loculus'" 2>&1) && psql_status=0 || psql_status=$?
    if keycloak_ready; then
      health=up
    else
      health=down
    fi
  fi

  realm=unknown
  if [ "$psql_status" -eq 0 ]; then
    case "$psql_output" in
      *1*) realm=present ;;
      *) realm=missing ;;
    esac
  else
    case "$psql_output" in
      *"does not exist"*) realm=missing ;;
      *) realm=unknown ;;
    esac
  fi

  if [ "$realm" = "missing" ]; then
    write_status down
    return
  fi
  if [ "$health" = "down" ]; then
    health_streak=$((health_streak + 1))
    if [ "$health_streak" -ge 2 ]; then
      write_status down
    fi
    return
  fi
  if [ "$realm" = "present" ] && [ "$health" = "up" ]; then
    health_streak=0
    write_status ok
  fi
}

mkdir -p "$(dirname "$status_file")"
passes=${KEYCLOAK_REALM_PASSES:-}
count=0
while true; do
  observe
  count=$((count + 1))
  if [ "${KEYCLOAK_REALM_ONCE:-}" = "1" ]; then
    exit 0
  fi
  if [ -n "$passes" ] && [ "$count" -ge "$passes" ]; then
    exit 0
  fi
  sleep "${KEYCLOAK_REALM_INTERVAL:-5}"
done
