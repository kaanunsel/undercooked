#!/usr/bin/env bash
set -euo pipefail

source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/common.sh"

release_ip=false
case "${1:-}" in
  "") ;;
  --release-ip) release_ip=true ;;
  -h|--help)
    echo "Usage: $0 [--release-ip]"
    echo "Destroy the Undercooked VM and firewall. Use --release-ip to also give up the static IP."
    exit 0
    ;;
  *) echo "Usage: $0 [--release-ip]" >&2; exit 2 ;;
esac
if (( $# > 1 )); then
  echo "Usage: $0 [--release-ip]" >&2
  exit 2
fi

terraform_init
keep_legacy_address
resources="$(terraform_state_list)"
if grep -Fxq -e 'google_compute_instance.undercooked_vm' -e 'google_compute_firewall.allow_game_tcp' <<< "${resources}"; then
  terraform -chdir="${TF_DIR}" destroy "${TF_VARS[@]}"
else
  echo "Terraform state contains no Undercooked VM or firewall."
fi

static_ip="$(find_static_ip)"
if [[ -n "${static_ip}" ]]; then
  if [[ "${release_ip}" == true ]]; then
    echo "Releasing ${static_ip}. A later deploy may receive a different address."
    gcloud compute addresses delete "${ADDRESS_NAME}" --project="${PROJECT_ID}" --region="${REGION}"
  else
    printf 'Preserved static IP: %s\n' "${static_ip}"
  fi
fi
