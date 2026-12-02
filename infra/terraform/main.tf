terraform {
  required_version = ">= 1.5.0"

  required_providers {
    google = {
      source  = "hashicorp/google"
      version = "~> 5.40"
    }
  }
}

provider "google" {
  project = var.project_id
  region  = var.region
  zone    = var.zone
}

# The deployment script reserves this address separately from the VM.
data "google_compute_address" "undercooked_ip" {
  name   = "undercooked-static-ip"
  region = var.region
}

resource "google_compute_firewall" "allow_game_tcp" {
  name    = "undercooked-allow-tcp-${var.server_port}"
  network = "default"

  allow {
    protocol = "tcp"
    ports    = [tostring(var.server_port)]
  }

  source_ranges = ["0.0.0.0/0"]
  target_tags   = ["undercooked-server"]
}

resource "google_compute_instance" "undercooked_vm" {
  name         = "undercooked-server"
  machine_type = var.machine_type
  zone         = var.zone
  tags         = ["undercooked-server"]

  boot_disk {
    initialize_params {
      image = "ubuntu-os-cloud/ubuntu-2404-lts-amd64"
      size  = 15
      type  = "pd-balanced"
    }
  }

  network_interface {
    network = "default"
    access_config {
      nat_ip = data.google_compute_address.undercooked_ip.address
    }
  }

  metadata_startup_script = <<-EOT
    #!/bin/bash
    set -euo pipefail

    apt-get update -y
    apt-get install -y openjdk-21-jre-headless

    install -d -o root -g root -m 0755 /opt/undercooked
    if ! id undercooked >/dev/null 2>&1; then
      useradd --system --user-group --no-create-home --shell /usr/sbin/nologin undercooked
    fi

    cat << 'SERVICE' > /etc/systemd/system/undercooked.service
    [Unit]
    Description=Undercooked TCP Game Server
    After=network.target

    [Service]
    Type=simple
    User=undercooked
    WorkingDirectory=/opt/undercooked
    ExecStart=/usr/bin/java -Xms128m -Xmx512m -jar /opt/undercooked/undercooked-server.jar ${var.server_port} --log-concurrency
    Restart=on-failure
    RestartSec=3
    StandardOutput=journal
    StandardError=journal

    [Install]
    WantedBy=multi-user.target
    SERVICE

    systemctl daemon-reload
    systemctl enable undercooked.service
    if [ -f /opt/undercooked/undercooked-server.jar ]; then
      systemctl restart undercooked.service
    fi
  EOT
}
