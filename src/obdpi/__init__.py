"""obdpi — vehicle gateway chạy trên Raspberry Pi 4.

Pipeline: Transport (ELM327/Vgate qua Bluetooth | SocketCAN | Replay | Simulator)
          -> CanFrame / SignalUpdate
          -> Logger (candump) + Decoder (DBC)
          -> VehicleStateStore + SafetyInterlock
          -> WebSocket JSON (hợp đồng v1, xem docs/CONTRACT.md)
"""

__version__ = "0.1.0"
CONTRACT_VERSION = 1
