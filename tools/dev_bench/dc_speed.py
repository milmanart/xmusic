"""aiortc -> aiortc DataChannel throughput on this PC (loopback), 32 KiB frames, 1 MiB high water like host.py."""
import asyncio, time
from aiortc import RTCPeerConnection

async def main():
    a, b = RTCPeerConnection(), RTCPeerConnection()
    got = {"n": 0}; done = asyncio.Event(); total = 8 * 1024 * 1024
    @b.on("datachannel")
    def on_dc(ch):
        @ch.on("message")
        def m(x):
            got["n"] += len(x)
            if got["n"] >= total: done.set()
    ch = a.createDataChannel("xa")
    await a.setLocalDescription(await a.createOffer()); await b.setRemoteDescription(a.localDescription)
    await b.setLocalDescription(await b.createAnswer()); await a.setRemoteDescription(b.localDescription)
    while ch.readyState != "open": await asyncio.sleep(0.01)
    frame = b"x" * 32768; t0 = time.time(); sent = 0
    while sent < total:
        while ch.bufferedAmount > 1024 * 1024: await asyncio.sleep(0.01)
        ch.send(frame); sent += len(frame)
    await done.wait(); dt = time.time() - t0
    print(f"{total/1e6:.1f} MB in {dt:.2f} s = {total/dt/1e6:.2f} MB/s (realtime PCM needs 0.19 MB/s)")
    await a.close(); await b.close()
asyncio.run(main())
