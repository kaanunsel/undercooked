#!/usr/bin/env bash

TF_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../terraform" && pwd)"
PROJECT_ID="project-72f15835-9e20-4691-877"
REGION="europe-west3"
ZONE="europe-west3-a"
VM_NAME="undercooked-server"
ADDRESS_NAME="undercooked-static-ip"
TF_VARS=(-var="project_id=${PROJECT_ID}" -var="region=${REGION}" -var="zone=${ZONE}")

terraform_init() {
  terraform -chdir="${TF_DIR}" init -input=false
}

find_static_ip() {
  gcloud compute addresses list --project="${PROJECT_ID}" --regions="${REGION}" \
    --filter="name=${ADDRESS_NAME}" --format='value(address)'
}

terraform_state_list() {
  if [[ -s "${TF_DIR}/terraform.tfstate" ]]; then
    terraform -chdir="${TF_DIR}" state list
  fi
}

keep_legacy_address() {
  local resources
  resources="$(terraform_state_list)"
  if grep -Fxq 'google_compute_address.undercooked_ip' <<< "${resources}"; then
    terraform -chdir="${TF_DIR}" state rm google_compute_address.undercooked_ip
  fi
}
