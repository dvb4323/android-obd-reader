"""obdpi — vehicle gateway (bản Python: công cụ trên PC + dự phòng Raspberry Pi OS; bản chính chạy Android ở android/).

Pipeline: Transport (ELM327/Vgate qua Bluetooth | SocketCAN | Replay | Simulator)
          -> CanFrame / SignalUpdate
          -> Logger (candump) + Decoder (DBC)
          -> VehicleStateStore + SafetyInterlock
          -> WebSocket JSON (hợp đồng v1, xem docs/CONTRACT.md)
"""

__version__ = "0.3.0"
CONTRACT_VERSION = 1
