"""One cancellable requests.post call, using MobileClaw's original arguments.

Credentials arrive through stdin. This worker owns no retry, planner or phone.
"""
from __future__ import annotations

import base64
import json
import sys

import requests


def main():
    request = json.load(sys.stdin)
    try:
        with requests.post(request["url"], headers=request["headers"],
                           json=request["payload"], timeout=request["timeout_s"]) as response:
            result = {"status": response.status_code, "headers": dict(response.headers),
                      "encoding": response.encoding,
                      "body_b64": base64.b64encode(response.content).decode("ascii")}
    except requests.RequestException as exc:
        result = {"transport_error": f"{type(exc).__name__}:{exc}",
                  "transport_timeout": isinstance(exc, requests.exceptions.Timeout)}
    json.dump(result, sys.stdout)


if __name__ == "__main__":
    main()
