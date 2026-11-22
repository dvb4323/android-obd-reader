#!/usr/bin/env bash
# Bật SocketCAN ở chế độ CHỈ NGHE (listen-only): Pi không bao giờ ACK/gửi frame lên bus của xe.
#   bash scripts/can0_up.sh            # can0, 500 kbit/s
#   bash scripts/can0_up.sh can1 250000
set -euo pipefail
IFACE="${1:-can0}"
BITRATE="${2:-500000}"
sudo ip link set "$IFACE" down 2>/dev/null || true
sudo ip link set "$IFACE" up type can bitrate "$BITRATE" listen-only on
ip -details link show "$IFACE"
echo "Kiểm tra nhanh:  candump -tz $IFACE"
