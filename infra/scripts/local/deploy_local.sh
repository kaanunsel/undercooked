#!/usr/bin/env bash
set -euo pipefail

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/common_local.sh"

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
  printf 'Kullanım: [UNDERCOOKED_INTERFACE=arayüz] %s\n' "$0"
  exit 0
fi
if (( $# != 0 )); then
  printf 'Kullanım: [UNDERCOOKED_INTERFACE=arayüz] %s\n' "$0" >&2
  exit 2
fi
command -v python3 >/dev/null || { echo 'Python 3 gerekli.' >&2; exit 1; }

network_interface="${UNDERCOOKED_INTERFACE:-}"
if [[ "$(uname -s)" == Darwin ]]; then
  if [[ -z "${network_interface}" ]]; then
    network_interface="$(networksetup -listallhardwareports | awk '/Hardware Port: Wi-Fi$/ { getline; print $2 }')"
    if [[ -z "${network_interface}" ]] || ! ipconfig getifaddr "${network_interface}" >/dev/null 2>&1; then
      network_interface="$(route -n get default 2>/dev/null | awk '/interface:/ { print $2 }')" || true
    fi
  fi
  lan_ip="$(ipconfig getifaddr "${network_interface}" 2>/dev/null)" || true
else
  command -v ip >/dev/null || { echo 'Ağ arayüzünü bulmak için ip komutu gerekli.' >&2; exit 1; }
  if [[ -z "${network_interface}" ]]; then
    network_interface="$(ip -4 route show default | awk '{ for (i=1; i<NF; i++) if ($i=="dev") { print $(i+1); exit } }')"
  fi
  lan_ip="$(ip -4 -o addr show dev "${network_interface}" scope global 2>/dev/null | awk 'NR==1 { split($4, addr, "/"); print addr[1] }')" || true
fi
case "${lan_ip}" in
  ""|127.*|169.254.*)
    echo 'Yerel IPv4 adresi bulunamadı. Wi-Fi bağlantısını kontrol et veya UNDERCOOKED_INTERFACE ile arayüzü seç.' >&2
    exit 1
    ;;
esac

lock_local_state
if ! local_server_running; then
  python3 - "${PORT}" <<'PY'
import socket
import sys

port = int(sys.argv[1])
with socket.socket() as probe:
    probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        probe.bind(("", port))
    except OSError as error:
        sys.exit(f"TCP {port} dinlemeye hazır değil: {error}")
PY

  if [[ -z "${JAVA_HOME:-}" && "$(uname -s)" == Darwin ]]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 21)"
  fi
  if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="${JAVA_HOME}/bin:${PATH}"
  fi

  make -C "${SERVER_DIR}" jar
  launched_pid="$(python3 - "${SERVER_JAR}" "${PORT}" "${LOG_FILE}" <<'PY'
import subprocess
import sys

jar, port, log_file = sys.argv[1:]
with open(log_file, "wb") as log:
    server = subprocess.Popen(
        ["java", "-jar", jar, port, "--log-concurrency"],
        stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT,
        start_new_session=True,
    )
print(server.pid)
PY
)"
  printf '%s\n' "${launched_pid}" > "${PID_FILE}"

  ready=false
  for ((attempt = 0; attempt < 20; attempt++)); do
    if ! kill -0 "${launched_pid}" 2>/dev/null; then
      break
    fi
    if local_server_running && "${LOCAL_SCRIPT_DIR}/check_local.sh" 127.0.0.1 >/dev/null 2>&1; then
      ready=true
      break
    fi
    sleep 0.2
  done
  if [[ "${ready}" != true ]]; then
    printf 'Yerel sunucu başlamadı. Log: %s\n' "${LOG_FILE}" >&2
    tail -10 "${LOG_FILE}" >&2
    exit 1
  fi
fi

printf '\nTelefonlarda Connect ekranına şunları gir (%s)\n' "${network_interface}"
printf '  Server IP / Host  %s\n  TCP Port          %s\n' "${lan_ip}" "${PORT}"
printf 'Bu bilgisayardan TCP kontrolü\n'
"${LOCAL_SCRIPT_DIR}/check_local.sh" "${lan_ip}" || true
printf '\nOdayı oluştur ve çıkan oda kodunu paylaş. Herkes aynı IP ve portla bağlanıp kodu Join by Code alanına girsin.\n'
printf 'Bir odada en fazla 4 şef oynayabilir. Daha kalabalıksanız aynı sunucuda ayrı odalar açın.\n'
printf 'Eduroam erişimini doğrulamak için aynı ağa bağlı başka bir cihazdan uygulamayla bağlan.\n'
printf 'Başka bir bilgisayardan TCP kontrolü için\n  ./infra/scripts/local/check_local.sh %s\n' "${lan_ip}"
printf 'Eduroam yerel TCP bağlantısını engellerse VM üzerinde oda açın. Herkes 35.198.138.6:%s adresini kullansın.\n' "${PORT}"
printf 'Log: %s\nDurdurmak için: %s/destroy_local.sh\n' "${LOG_FILE}" "${LOCAL_SCRIPT_DIR}"
