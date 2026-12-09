"""python -m connect_server [--host 127.0.0.1] [--port 8095] [--data ./data] [--trust-proxy]"""
from __future__ import annotations

import argparse
import asyncio
import logging
import os
import signal
from pathlib import Path

from .server import run


def main() -> None:
    ap = argparse.ArgumentParser(prog="connect_server", description="xMusic Connect broker")
    ap.add_argument("--host", default=os.environ.get("XC_HOST", "127.0.0.1"))
    ap.add_argument("--port", type=int, default=int(os.environ.get("XC_PORT", "8095")))
    ap.add_argument("--data", default=os.environ.get("XC_DATA", "./data"))
    ap.add_argument("--trust-proxy", action="store_true", default=os.environ.get("XC_TRUST_PROXY") == "1",
                    help="take the client IP from X-Real-IP on connections from 127.0.0.1 (nginx)")
    ap.add_argument("--google-client-ids", default=os.environ.get("XC_GOOGLE_CLIENT_IDS", ""),
                    help="comma-separated OAuth client ids whose Google ID tokens are accepted (desktop, web/Android)")
    args = ap.parse_args()
    audiences = {a.strip() for a in args.google_client_ids.split(",") if a.strip()}
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    logging.getLogger("websockets").setLevel(logging.WARNING)

    async def main_async() -> None:
        stop = asyncio.Event()
        loop = asyncio.get_running_loop()
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                loop.add_signal_handler(sig, stop.set)
            except (NotImplementedError, AttributeError):  # Windows: Ctrl+C raises KeyboardInterrupt instead
                pass
        await run(args.host, args.port, Path(args.data), args.trust_proxy, stop=stop, google_audiences=audiences)

    try:
        asyncio.run(main_async())
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
