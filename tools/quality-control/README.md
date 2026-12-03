# Connection Quality control point

The Android control URL is set in **Settings → Testing → SSE/WSS control point**. Set it to the HTTPS base URL of a service you operate or have permission to use. Use the base URL without credentials, query parameters, or a fragment. The existing gateway URL remains a separate HTTP availability check.

Run the reference service with Python 3.11 or later.

```sh
python3 -m venv .venv
.venv/bin/pip install -r tools/quality-control/requirements.txt
.venv/bin/python tools/quality-control/server.py --host 127.0.0.1 --port 8080
```

Terminate TLS on a reverse proxy with a publicly trusted certificate. Disable buffering and caching for SSE, preserve WebSocket upgrades, and set the proxy's idle limit above 100 seconds. The endpoint does not need profile data or user tokens. Sessions use random identifiers and expire after three minutes. Rate-limit session creation at the reverse proxy if exposing the service publicly.

```sh
.venv/bin/python -m unittest discover -s tools/quality-control -v
```

The quick scenario targets 16 seconds of stream observation and the deep scenario targets 90. Deep load windows start at 40 and 54 seconds. Server events are silent from 65 to 73 and from 79 to 87 seconds. The Android client uses elapsed time on each side and reconciles event and command IDs with the session journal. Journal verification is required for a deep rating. A missing control point leaves a preliminary transport result.
