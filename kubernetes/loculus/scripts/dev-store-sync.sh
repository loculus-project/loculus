#!/bin/sh
# Keep the ephemeral Postgres and MinIO containers restarting as a pair.
#
# Those images declare VOLUME for their data directories. containerd keeps that
# data under the container directory, so it is discarded when the container is
# recreated and kept when the other container is not. A database container that
# dies alone then hands out file ids from the start while MinIO still has the
# previous objects (uploads fail with 412). This process shares the pod PID
# namespace, remembers the main postgres and minio pids, and signals the other
# main process when one of them changes. Kubelet recreates that container, and
# both stores come back empty.
#
# Killing is skipped until a pid has been adopted, and a pid is adopted only
# while both main processes are present. A restart of one store therefore
# produces one signal, then both new pids are adopted together, instead of the
# two containers taking turns restarting each other.

state_dir=${DEV_STORE_SYNC_DIR:-/dev-store-sync}
interval=${DEV_STORE_SYNC_INTERVAL:-2}
adopted_postgres=$state_dir/adopted-postgres
adopted_minio=$state_dir/adopted-minio

read_file() {
  if [ -f "$1" ]; then
    cat "$1"
  fi
}

process_table() {
  if [ -n "${DEV_STORE_SYNC_PS:-}" ]; then
    cat "$DEV_STORE_SYNC_PS"
    return
  fi
  ps -o pid,ppid,comm
}

pid_from_table() {
  role=$1
  while read -r pid ppid comm _; do
    if [ "$pid" = "PID" ] || [ "$pid" = "pid" ]; then
      continue
    fi
    if [ "$comm" != "$role" ]; then
      continue
    fi
    # The pod pause process is pid 1. A container's main process is its child.
    # Worker processes (postgres backends) are children of that main process.
    if [ "$ppid" = "0" ] || [ "$ppid" = "1" ]; then
      printf '%s\n' "$pid"
      break
    fi
  done
}

signal_pid() {
  if [ -n "${DEV_STORE_SYNC_KILL_LOG:-}" ]; then
    printf '%s\n' "$1" >> "$DEV_STORE_SYNC_KILL_LOG"
    return
  fi
  echo "dev-store-sync: restarting pid $1 so the ephemeral database and MinIO lose data together" >&2
  kill -TERM "$1" 2>/dev/null || true
}

adopt() {
  printf '%s\n' "$1" > "$adopted_postgres"
  printf '%s\n' "$2" > "$adopted_minio"
}

observe() {
  if ! table=$(process_table); then
    echo "dev-store-sync: unable to list processes; leaving both stores running" >&2
    return
  fi
  postgres=$(printf '%s\n' "$table" | pid_from_table postgres)
  minio=$(printf '%s\n' "$table" | pid_from_table minio)
  previous_postgres=$(read_file "$adopted_postgres")
  previous_minio=$(read_file "$adopted_minio")

  if [ -z "$previous_postgres" ] || [ -z "$previous_minio" ]; then
    if [ -n "$postgres" ] && [ -n "$minio" ]; then
      adopt "$postgres" "$minio"
    fi
    return
  fi

  postgres_changed=0
  minio_changed=0
  if [ "$postgres" != "$previous_postgres" ]; then
    postgres_changed=1
  fi
  if [ "$minio" != "$previous_minio" ]; then
    minio_changed=1
  fi

  if [ "$postgres_changed" -eq 1 ] && [ "$minio_changed" -eq 0 ] && [ -n "$minio" ]; then
    signal_pid "$minio"
    return
  fi
  if [ "$minio_changed" -eq 1 ] && [ "$postgres_changed" -eq 0 ] && [ -n "$postgres" ]; then
    signal_pid "$postgres"
    return
  fi
  if [ "$postgres_changed" -eq 1 ] && [ "$minio_changed" -eq 1 ] && [ -n "$postgres" ] && [ -n "$minio" ]; then
    adopt "$postgres" "$minio"
  fi
}

mkdir -p "$state_dir"
while true; do
  observe
  if [ "${DEV_STORE_SYNC_ONCE:-}" = "1" ]; then
    exit 0
  fi
  sleep "$interval"
done
