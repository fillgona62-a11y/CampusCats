"""Request-scoped operational logging with no request or provider payloads."""
import logging
import re
import ssl
import time
from contextvars import ContextVar
from urllib.error import HTTPError, URLError
from uuid import uuid4


LOG = logging.getLogger("gunicorn.error.campuscats")
request_id = ContextVar("campus_request_id", default=None)


def begin(value):
    # Go emits 16 random bytes encoded as lowercase hex.
    safe_id = value if re.fullmatch(r"[0-9a-f]{32}", value or "") else uuid4().hex
    return request_id.set(safe_id)


def event(stage, outcome, started, *, config=None, model=None):
    correlation = request_id.get()
    if correlation is None:
        return
    scope = (config or {}).get("scope")
    scope = scope if scope in ("personal", "shared") else "environment" if config else "-"
    safe_model = model if (isinstance(model, str) and "://" not in model and model != (config or {}).get("api_key")
                           and re.fullmatch(r"[A-Za-z0-9._:/-]{1,160}", model)) else "-"
    LOG.info(
        "request_id=%s stage=%s outcome=%s scope=%s model=%s elapsed_ms=%d",
        correlation, stage, outcome, scope, safe_model,
        (time.monotonic() - started) * 1000,
    )


def upstream_failure(error):
    if isinstance(error, HTTPError):
        return f"http_{error.code}"
    if isinstance(error, URLError):
        error = error.reason
    if isinstance(error, TimeoutError):
        return "timeout"
    if isinstance(error, ssl.SSLError):
        return "tls_error"
    if isinstance(error, OSError):
        return "transport_error"
    # Account providers turn upstream statuses into a bounded public error.
    match = re.match(r"服务商返回 HTTP ([1-5][0-9]{2})[，,. ]", str(error)) if isinstance(error, ValueError) else None
    return f"http_{match[1]}" if match else "invalid_response"
