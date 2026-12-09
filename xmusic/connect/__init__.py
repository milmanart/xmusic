"""xMusic Connect client and GPU offload host (docs/ARCHITECTURE.md §6–7)."""
from .client import ConnectClient
from .host import GpuHost, pack_frame, unpack_frame

__all__ = ["ConnectClient", "GpuHost", "pack_frame", "unpack_frame"]
