#!/usr/bin/env bash

LOCAL_SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER_DIR="$(cd "${LOCAL_SCRIPT_DIR}/../../../server" && pwd)"
SERVER_JAR="${SERVER_DIR}/dist/undercooked-server.jar"
STATE_DIR="${SERVER_DIR}/dist/local"
PID_FILE="${STATE_DIR}/server.pid"
LOG_FILE="${STATE_DIR}/server.log"
PORT=6789

lock_local_state() {
  mkdir -p "${STATE_DIR}"
  if ! mkdir "${STATE_DIR}/lock" 2>/dev/null; then
    printf 'Yerel sunucu için başka bir başlatma veya durdurma işlemi var: %s\n' "${STATE_DIR}/lock" >&2
    return 1
  fi
  trap 'rmdir "${STATE_DIR}/lock"' EXIT
}

local_server_running() {
  [[ -f "${PID_FILE}" ]] && read -r server_pid < "${PID_FILE}" &&
    [[ "${server_pid}" =~ ^[1-9][0-9]*$ ]] &&
    [[ "$(ps -ww -p "${server_pid}" -o command=)" == *" -jar ${SERVER_JAR} ${PORT} --log-concurrency" ]]
}
