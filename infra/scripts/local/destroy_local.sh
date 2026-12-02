#!/usr/bin/env bash
set -euo pipefail

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/common_local.sh"

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
  printf 'Kullanım: %s\n' "$0"
  exit 0
fi
if (( $# != 0 )); then
  printf 'Kullanım: %s\n' "$0" >&2
  exit 2
fi

lock_local_state
if local_server_running; then
  kill -TERM "${server_pid}"
  for ((attempt = 0; attempt < 50; attempt++)); do
    if ! local_server_running; then
      break
    fi
    sleep 0.2
  done
  if local_server_running; then
    printf 'Yerel sunucu henüz kapanmadı. Log: %s\n' "${LOG_FILE}" >&2
    exit 1
  fi
  echo 'Yerel Undercooked sunucusu durdu.'
else
  echo 'Çalışan bir yerel Undercooked sunucusu yok.'
fi
rm -f "${PID_FILE}"
