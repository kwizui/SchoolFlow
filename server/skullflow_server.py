#!/usr/bin/env python3
"""Compatibility entry point delegating to schoolflow_server.py."""

from schoolflow_server import *  # noqa: F401,F403

if __name__ == "__main__":
    srv = run_server()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        srv.shutdown()
