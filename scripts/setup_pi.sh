#!/usr/bin/env bash
# Cài obdpi trên Raspberry Pi OS 64-bit (Bookworm) + đăng ký service systemd.
#   bash scripts/setup_pi.sh                                  # dùng config/vgate_icar_pro_2s.yaml
#   bash scripts/setup_pi.sh config/socketcan.yaml            # phương án dây
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
RUN_USER="${SUDO_USER:-$USER}"
CONFIG="${1:-config/vgate_icar_pro_2s.yaml}"

echo "==> Cài gói hệ thống"
sudo apt-get update
sudo apt-get install -y python3-venv python3-dev bluez can-utils

echo "==> Quyền Bluetooth cho user $RUN_USER"
sudo usermod -aG bluetooth "$RUN_USER" || true

echo "==> Python venv + obdpi"
cd "$REPO_DIR"
python3 -m venv .venv
.venv/bin/pip install --upgrade pip
.venv/bin/pip install -e .

echo "==> systemd service (config: $CONFIG)"
sed -e "s|@USER@|$RUN_USER|g" -e "s|@DIR@|$REPO_DIR|g" -e "s|@CONFIG@|$CONFIG|g" \
    systemd/obdpi.service | sudo tee /etc/systemd/system/obdpi.service >/dev/null
sudo systemctl daemon-reload
sudo systemctl enable obdpi.service

cat <<EOF

Xong. Việc còn lại:
  1. Pair Vgate (PIN 1234) và điền MAC vào $CONFIG  -> xem docs/PI_SETUP.md
  2. Chạy probe 1 lần:   .venv/bin/python -m obdpi probe --rfcomm <MAC>
  3. Start service:      sudo systemctl start obdpi && journalctl -u obdpi -f
EOF
