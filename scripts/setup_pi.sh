#!/usr/bin/env bash
# Cài obdpi trên Raspberry Pi OS 64-bit (Bookworm) + đăng ký service systemd.
#   bash scripts/setup_pi.sh                                  # dùng config/vgate_icar_pro_2s.yaml
#   bash scripts/setup_pi.sh config/socketcan.yaml            # phương án dây
#   bash scripts/setup_pi.sh /media/usb/obdpi/car.yaml        # đường dẫn tuyệt đối cũng được
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
RUN_USER="${SUDO_USER:-$USER}"
CONFIG="${1:-config/vgate_icar_pro_2s.yaml}"
case "$CONFIG" in
  /*) CONFIG_PATH="$CONFIG" ;;            # tuyệt đối: dùng nguyên
  *)  CONFIG_PATH="$REPO_DIR/$CONFIG" ;;  # tương đối: tính theo thư mục repo
esac
if [ ! -f "$CONFIG_PATH" ]; then
  echo "Không tìm thấy config: $CONFIG_PATH" >&2
  exit 1
fi

# Thoát các ký tự đặc biệt của sed (dấu phân cách |, & và \) trước khi thay đường dẫn vào template.
sed_escape() { printf '%s' "$1" | sed -e 's/[|&\]/\\&/g'; }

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

echo "==> systemd service (config: $CONFIG_PATH)"
sed -e "s|@USER@|$(sed_escape "$RUN_USER")|g" \
    -e "s|@DIR@|$(sed_escape "$REPO_DIR")|g" \
    -e "s|@CONFIG_PATH@|$(sed_escape "$CONFIG_PATH")|g" \
    systemd/obdpi.service | sudo tee /etc/systemd/system/obdpi.service >/dev/null
sudo systemd-analyze verify /etc/systemd/system/obdpi.service || true
sudo systemctl daemon-reload
sudo systemctl enable obdpi.service

cat <<EOF

Xong. Việc còn lại:
  1. Pair Vgate (PIN 1234) và điền MAC vào $CONFIG_PATH  -> xem docs/PI_SETUP.md
  2. Chạy probe 1 lần:   .venv/bin/python main.py probe --rfcomm <MAC>
  3. Start service:      sudo systemctl start obdpi && journalctl -u obdpi -f
EOF
