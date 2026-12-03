"""Give pre-verification contract tests an already issued test challenge."""
import io
import json
import os
from contextlib import closing
from unittest.mock import patch

from catalog import connect
from database import clock_seconds
from registration import code_digest


TEST_CODE_KEY = "local-registration-fixture-only-2026"


def call_with_registration_fixture(app, env, start):
    if env.get("PATH_INFO") != "/api/register" or env.get("REQUEST_METHOD") != "POST":
        return app(env, start)
    payload = json.loads(env["wsgi.input"].read())
    email = payload["email"].strip().lower()
    code = "345678"
    request_id = "registration-fixture"
    with closing(connect(app.db_path)) as db, db:
        db.execute("""INSERT INTO registration_codes(email,code_digest,expires_at,attempts,request_id)
                      VALUES(?,?,?,0,?) ON CONFLICT(email) DO UPDATE SET
                      code_digest=excluded.code_digest,expires_at=excluded.expires_at,attempts=0,
                      request_id=excluded.request_id""",
                   (email, code_digest(TEST_CODE_KEY.encode(), email, request_id, code),
                    clock_seconds(db) + 600, request_id))
    raw = json.dumps({**payload, "verification_code": code}).encode()
    env = {**env, "wsgi.input": io.BytesIO(raw), "CONTENT_LENGTH": str(len(raw))}
    with patch.dict(os.environ, {"CAMPUS_REGISTRATION_CODE_KEY": TEST_CODE_KEY}):
        return app(env, start)
