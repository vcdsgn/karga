#!/usr/bin/env python3
"""Development-only: run karga-whisper with a stub engine (no model load).

Used to exercise karga-core's speech adapter end to end without a speech model.
Transcripts are placeholders; this proves protocol and integration, not quality.

    python3 tools/run_stub.py --port 8906 --token dev-only-token
"""

import argparse
import logging
import sys
from pathlib import Path

from aiohttp import web

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import server


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8906)
    ap.add_argument("--token", required=True)
    args = ap.parse_args()
    if args.host not in ("127.0.0.1", "localhost", "::1"):
        raise SystemExit("stub runner binds loopback only")
    logging.basicConfig(level=logging.INFO)
    cfg = {
        "host": args.host,
        "port": args.port,
        "token": args.token,
        "model_dir": "unused",
    }
    app = server.build_app(cfg, server.StubTranscriber(full="stub transcript"))
    web.run_app(app, host=args.host, port=args.port, print=None)


if __name__ == "__main__":
    main()
