#!/usr/bin/env bash
set -euo pipefail

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/common.sh"
SERVER_DIR="${TF_DIR}/../../server"

if [[ "$(uname -s)" == Darwin && -z "${JAVA_HOME:-}" ]]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 21)"
  export JAVA_HOME PATH="${JAVA_HOME}/bin:${PATH}"
fi

echo "Testing and building the server JAR..."
make -C "${SERVER_DIR}" test jar

terraform_init
static_ip="$(find_static_ip)"
if [[ -z "${static_ip}" ]]; then
  echo "Reserving a regional static IP..."
  gcloud compute addresses create "${ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}"
  static_ip="$(find_static_ip)"
fi
if [[ -z "${static_ip}" ]]; then
  echo "No static IP was found for ${ADDRESS_NAME}." >&2
  exit 1
fi
keep_legacy_address
printf 'Static IP: %s\n' "${static_ip}"

terraform -chdir="${TF_DIR}" apply -input=false -auto-approve "${TF_VARS[@]}"
server_port="$(terraform -chdir="${TF_DIR}" output -raw server_port)"

ssh_vm() {
  gcloud compute ssh "${VM_NAME}" --project="${PROJECT_ID}" --zone="${ZONE}" \
    --quiet --ssh-flag=-oConnectTimeout=5 --command="$1"
}

echo "Waiting for the VM and its startup script..."
for ((attempt = 1; attempt <= 30; attempt++)); do
  if startup_output="$(ssh_vm 'command -v java >/dev/null && test -f /etc/systemd/system/undercooked.service' 2>&1)"; then
    break
  fi
  if (( attempt == 30 )); then
    printf 'VM setup did not finish. Last SSH output:\n%s\n' "${startup_output}" >&2
    exit 1
  fi
  sleep 5
done

upload_path="/tmp/undercooked-server-$(date +%s)-$$.jar"
staged_jar="/opt/undercooked/.${upload_path##*/}"
gcloud compute scp "${SERVER_DIR}/dist/undercooked-server.jar" "${VM_NAME}:${upload_path}" \
  --project="${PROJECT_ID}" --zone="${ZONE}" --quiet
ssh_vm "set -e
sudo install -o root -g root -m 0644 '${upload_path}' '${staged_jar}'
sudo mv '${staged_jar}' /opt/undercooked/undercooked-server.jar
rm -f '${upload_path}'
sudo systemctl restart undercooked.service"

python3 - "${static_ip}" "${server_port}" <<'PY'
import json
import socket
import sys
import time

host, port = sys.argv[1], int(sys.argv[2])
for attempt in range(15):
    try:
        with socket.create_connection((host, port), timeout=3) as conn:
            with conn.makefile("rb") as replies:
                if json.loads(replies.readline()).get("type") == "WELCOME":
                    break
    except (OSError, ValueError):
        pass
    if attempt < 14:
        time.sleep(2)
else:
    sys.exit(f"Could not read WELCOME from {host}:{port}. Check undercooked.service logs.")
PY

printf 'Deploy complete. Static IP: %s\nGame server: %s:%s\n' "${static_ip}" "${static_ip}" "${server_port}"
