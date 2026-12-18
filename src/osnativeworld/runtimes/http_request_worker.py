"""Execute one HTTP request for the parent's cancellable wall-clock envelope.

This worker owns no retries, model history, or Android actions. Request bytes
and credentials arrive through stdin, never command arguments or a file.
The parent kills and reaps it on timeout or cancellation, including while DNS,
headers, a successful body, or an HTTP error body are still being read.
"""

from __future__ import annotations

import base64
import json
import sys
from urllib import error, request


def main() -> None:
    payload = json.load(sys.stdin)
    http_request = request.Request(
        payload["url"],
        data=base64.b64decode(payload["body_b64"], validate=True),
        headers=payload["headers"],
        method="POST",
    )
    try:
        try:
            response = request.urlopen(http_request, timeout=payload["timeout_s"])
        except error.HTTPError as exc:
            response = exc
        with response:
            result = {
                "status": response.code,
                "http_error": isinstance(response, error.HTTPError),
                "headers": list(response.headers.items()),
                "body_b64": base64.b64encode(response.read()).decode("ascii"),
            }
    except Exception as exc:
        # The parent owns sanitization, retry decisions and the final log.
        result = {"transport_error": f"{type(exc).__name__}: {exc}"}
    json.dump(result, sys.stdout)


if __name__ == "__main__":
    main()
