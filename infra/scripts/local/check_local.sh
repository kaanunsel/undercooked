#!/usr/bin/env bash
set -euo pipefail

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
  printf 'Kullanım: %s SUNUCU_IP\n' "$0"
  exit 0
fi
if (( $# != 1 )); then
  printf 'Kullanım: %s SUNUCU_IP\n' "$0" >&2
  exit 2
fi

python3 - "$1" <<'PY'
import json
import socket
import sys

host, port = sys.argv[1], 6789
try:
    with socket.create_connection((host, port), timeout=3) as conn:
        with conn.makefile("rb") as replies:
            if json.loads(replies.readline(4096)).get("type") != "WELCOME":
                raise ValueError("WELCOME mesajı gelmedi")
except (OSError, ValueError, AttributeError) as error:
    sys.exit(f"Undercooked {host}:{port} bağlantısı başarısız: {error}")

print(f"Undercooked {host}:{port} bağlantısı doğrulandı (WELCOME).")
PY
