"""Exercise the public Go API against a fresh PostgreSQL database and Python vision."""

import argparse
import base64
import hashlib
import hmac
import io
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from unittest.mock import patch
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from wsgiref.simple_server import WSGIRequestHandler, make_server

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "server"))
from PIL import Image
import catalog
import providers
from app import LocalServer
from vision_service import create_gateway_app


class QuietHandler(WSGIRequestHandler):
    def log_message(self, *args):
        pass


def request(origin, path, payload=None, cookie=""):
    encoded = json.dumps(payload).encode() if payload is not None else None
    headers = {"Content-Type": "application/json", "Cookie": cookie}
    try:
        response = urlopen(Request(origin + path, encoded, headers), timeout=20)
    except HTTPError as error:
        response = error
    with response:
        body = response.read()
        if response.headers.get_content_type() == "application/json":
            body = json.loads(body)
        return response.status, body, response.headers


def account(origin, username):
    email = username + "@example.edu"
    path = Path(os.environ["CAMPUS_DATA_DIR"]) / "campus.sqlite3"
    request_id = "integration-" + username
    code = "286953"
    message = f"register\0{email}\0{request_id}\0{code}".encode()
    key = os.environ["CAMPUS_REGISTRATION_CODE_KEY"].encode()
    with closing(catalog.connect(path)) as db, db:
        db.execute("INSERT INTO registration_codes(email,code_digest,expires_at,request_id) VALUES(?,?,?,?)",
                   (email, hmac.new(key, message, hashlib.sha256).hexdigest(), int(time.time()) + 600, request_id))
    status, payload, headers = request(origin, "/api/register", {
        "email": email, "password": "test-password-123", "nickname": username, "verification_code": code,
    })
    assert status == 200, (status, payload)
    return headers["Set-Cookie"].split(";", 1)[0], payload["user"]["id"]


def photo(color):
    output = io.BytesIO()
    Image.new("RGB", (160, 160), color).save(output, "JPEG")
    return "data:image/jpeg;base64," + base64.b64encode(output.getvalue()).decode()


def simulated_evidence(_db, _media_dir, _uid, _photo, boxes, area, _targets, consent):
    new = .61 if consent and area == "自动新猫" else .60
    options = [{"key": "new", "name": "新猫", "weight": new},
               {"key": "unclear", "name": "证据不足", "weight": 1 - new}]
    estimate = {"decision": "new" if new > .60 else "poll", "choice": "new" if new > .60 else None,
                "calibrated": False, "choices": options}
    return ([{"identity_estimate": estimate, "ai_profile": {"coat": "橘白"},
              "record_status": {"status": "ambiguous"}} for _ in boxes], None)


def exercise_agent(go, python, path, member, reviewer, reviewer_id):
    assert request(go, "/api/agent/settings")[0] == 401
    with closing(catalog.connect(path)) as db, db:
        db.execute("UPDATE users SET role='reviewer' WHERE id=?", (reviewer_id,))
    payload = {"scope": "shared", "action": "save", "base_url": "https://example.org/v1/chat/completions/",
               "chat_model": "campus-fixture", "vision_model": "vision-fixture",
               "api_key": "fixture-only-key", "protocol": "chat"}
    assert request(go, "/api/agent/settings", payload, member)[0] == 403
    assert request(go, "/api/agent/settings", payload, reviewer)[:2] == (200, {"ok": True})
    status, settings, _ = request(go, "/api/agent/settings", cookie=reviewer)
    assert status == 200 and settings == {"personal": None, "shared": {
        "base_url": "https://example.org/v1", "chat_model": "campus-fixture",
        "vision_model": "vision-fixture", "protocol": "chat",
    }}, settings
    assert request(go, "/api/agent/settings", cookie=member)[1] == {"personal": None}
    with closing(catalog.connect(path)) as db, db:
        provider = providers.effective(db, None, path.parent)
        assert provider["api_key"] == "fixture-only-key"
    assert request(go, "/api/agent/settings", dict(payload, api_key="", chat_model="reused-key"), reviewer)[0] == 200
    result = request(go, "/api/agent/settings", dict(payload, action="test", api_key=""), reviewer)
    assert result[:2] == (200, {"ok": True, "model": "campus-fixture",
                              "vision_model": "vision-fixture", "vision_tested": True}), result[:2]
    status, result, headers = request(go, "/api/agent/settings",
                                      dict(payload, action="test", test_target="vision", chat_model="", api_key=""), reviewer)
    assert status == 200 and result["vision_tested"] and not result["chat_tested"], (status, result)
    trace_id = headers["X-Request-ID"]
    assert len(trace_id) == 32 and all(ch in "0123456789abcdef" for ch in trace_id), trace_id
    status, result, _ = request(go, "/api/agent/settings",
                                 dict(payload, action="test", test_target="chat", api_key=""), reviewer)
    assert status == 200 and result["chat_tested"] and not result["vision_tested"], (status, result)
    assert request(go, "/api/agent/status", cookie=member)[1]["chat_model"] == "reused-key"
    personal = dict(payload, scope="personal", chat_model="personal-fixture")
    assert request(python, "/api/agent/settings", personal, member)[0] == 200
    assert request(go, "/api/agent/status", cookie=member)[1]["chat_model"] == "personal-fixture"
    assert request(go, "/api/agent/chat", {"message": "介绍图鉴"}, member)[0] == 200
    assert request(go, "/api/agent/settings", {"scope": "personal", "action": "remove"}, member)[0] == 200
    assert request(go, "/api/agent/status", cookie=member)[1]["chat_model"] == "reused-key"


def exercise(go, python, path):
    assert request(go, "/api/session")[1] == {"user": None}
    cookie, uid = account(python, "first")
    assert request(go, "/api/session", cookie=cookie)[1]["user"]["id"] == uid
    second, uid2 = account(go, "second")
    assert request(python, "/api/session", cookie=second)[1]["user"]["id"] == uid2
    initial_go = request(go, "/api/me", cookie=cookie)[1]
    initial_python = request(python, "/api/me", cookie=cookie)[1]
    assert initial_go["badge_catalog"] == initial_python["badge_catalog"]
    assert initial_go["profile"] == initial_python["profile"]
    assert request(python, "/api/me/avatar", {"preset": "avatar-18"}, cookie)[0] == 200
    profile = request(go, "/api/me/profile", {"bio": "巡猫", "share": True}, cookie)[1]["profile"]
    url = "/api/profiles/" + profile["share_token"]
    assert request(python, url)[0] == 401
    shared_python = request(python, url, cookie=second)[1]
    assert request(go, url, cookie=second)[1] == shared_python
    assert shared_python == {"profile": {"nickname": "first", "bio": "巡猫", "avatar_preset": "avatar-18",
                                         "avatar_url": None}, "badges": []}
    assert request(go, "/api/me/avatar", {"image": photo("orange")}, cookie)[0] == 200
    assert request(python, url + "/avatar", cookie=second)[:2] == request(go, url + "/avatar", cookie=second)[:2]
    assert request(python, "/api/me/profile", {"share": False}, cookie)[0] == 200
    assert request(go, url, cookie=second)[0] == 404
    assert request(go, "/")[0] == 200
    assert request(go, "/sw.js")[0] == 200

    body = {"request_id": "retry-identical", "photo": photo("orange"), "area": "自动新猫",
            "boxes": [[0, 0, 1, 1]], "note": "跨语言投稿", "automatic": True, "cloud_photo": True}
    with ThreadPoolExecutor(max_workers=8) as workers:
        published = list(workers.map(lambda _: request(go, "/api/sightings", body, cookie)[:2], range(8)))
    assert all(status in (200, 503) for status, _ in published), published
    # A bounded vision queue can tell concurrent clients to retry during bursts.
    status, result, _ = request(go, "/api/sightings", body, cookie)
    assert status == 200 and result["community"][0]["state"] == "private_name", result
    sid = result["sightings"][0]["id"]
    assert all(payload["sightings"][0]["id"] == sid for status, payload in published if status == 200)
    assert request(go, "/api/sightings", dict(body, note="different"), cookie)[0] == 409
    assert request(go, f"/api/community/{sid}/name", {"name": "抢先命名"}, second)[0] == 403
    assert request(go, f"/api/community/{sid}/name", {"name": "琴园橘"}, cookie)[0] == 200
    original = result["sightings"][0]["frame_url"]
    assert request(go, original, cookie=cookie)[0] == 200
    assert request(go, original, cookie=second)[0] == 404

    body.update(request_id="poll-threshold", photo=photo("white"), area="联合识别门槛")
    status, result, _ = request(go, "/api/sightings", body, cookie)
    assert status == 200 and result["community"][0]["state"] == "poll", (status, result)
    sid = result["sightings"][0]["id"]
    assert request(go, f"/api/community/{sid}/vote", {"choice": "new"}, cookie)[0] == 200
    assert request(go, f"/api/community/{sid}/vote", {"choice": "new"}, cookie)[0] == 409
    assert request(go, f"/api/community/{sid}/vote", {"choice": "unclear"}, second)[0] == 200
    with closing(catalog.connect(path)) as db, db:
        db.execute("UPDATE community_topics SET closes=? WHERE sighting_id=?", (int(time.time()) - 1, sid))
    assert request(go, "/api/community", cookie=cookie)[0] == 200
    assert request(go, f"/api/community/{sid}/vote", {"choice": "new"}, second)[0] == 409
    with closing(catalog.connect(path)) as db:
        outcome = db.execute("SELECT result FROM community_topics WHERE sighting_id=?", (sid,)).fetchone()[0]
        count = db.execute("SELECT COUNT(*) FROM frames").fetchone()[0]
        notices = db.execute("SELECT COUNT(*) FROM community_notifications WHERE sighting_id=?", (sid,)).fetchone()[0]
    assert (outcome, count, notices) == ("tie", 2, 1), (outcome, count, notices)

    for route in ("/api/home", "/api/journal", f"/api/cats/{1}", "/api/map/sightings", "/api/areas"):
        go_result = request(go, route, cookie=cookie)
        python_result = request(python, route, cookie=cookie)
        assert go_result[:2] == python_result[:2], (route, go_result[:2], python_result[:2])
    assert request(go, "/internal/v1/receipt", {"_user_id": uid, "frame_id": 1})[0] == 404
    exercise_agent(go, python, path, cookie, second, uid2)
    legacy = dict(body, request_id="legacy-without-consent", photo=photo("purple"))
    del legacy["cloud_photo"]
    status, result, _ = request(go, "/api/sightings", legacy, cookie)
    assert status == 200 and result["sightings"][0]["status"] == "pending" and "community" not in result, (status, result)
    pending_id = result["sightings"][0]["id"]
    assert request(go, f"/api/review/{pending_id}/similar", cookie=second)[0] == 200
    assert request(go, f"/api/review/{pending_id}/similar", cookie=cookie)[0] == 403
    assert request(go, "/api/review", cookie=second)[1]["sightings"][0]["id"] == pending_id
    assert any(row["id"] == pending_id for row in request(go, "/api/me", cookie=cookie)[1]["sightings"])
    print("Go/Python sessions, upload retries, private images, decisions, poll ties and public read parity passed.")
    return cookie


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("go_binary", type=Path)
    args = parser.parse_args()
    if not os.environ.get("CAMPUS_TEST_DATABASE_URL"):
        parser.error("Set CAMPUS_TEST_DATABASE_URL to a new, disposable PostgreSQL database.")
    with tempfile.TemporaryDirectory() as temp:
        os.environ.update(CAMPUS_DATABASE_URL=os.environ["CAMPUS_TEST_DATABASE_URL"], CAMPUS_DATA_DIR=temp,
                          CAMPUS_VISION_KEY="local-fixture-only-0123456789-123456", CAMPUS_SECURE_COOKIE="0",
                          CAMPUS_REGISTRATION_CODE_KEY="integration-only-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                          CAMPUS_ACCEL_MEDIA="0", CAMPUS_DISABLE_DEFAULT_ADMIN="1", CAMPUS_TRUST_LOCAL_PROXY="1")
        subprocess.run([sys.executable, "-B", str(ROOT / "server/migrate_postgres.py"), "--init"], check=True)
        with closing(catalog.connect(Path(temp) / "campus.sqlite3")) as db:
            for table in ("users", "frames"):
                if db.execute(f"SELECT EXISTS(SELECT 1 FROM {table})").fetchone()[0]:
                    parser.error("Use a disposable PostgreSQL database with no existing users or frames.")
        response = {"choices": [{"message": {"content": "OK"}}]}
        with (patch.object(catalog, "_recognize_upload", side_effect=simulated_evidence),
              patch.object(providers, "completion", return_value=response)):
            with make_server("127.0.0.1", 0, create_gateway_app(), LocalServer, QuietHandler) as service:
                python = f"http://127.0.0.1:{service.server_port}"
                thread = threading.Thread(target=service.serve_forever, daemon=True)
                thread.start()
                with socket.socket() as port:
                    port.bind(("127.0.0.1", 0))
                    bind = f"127.0.0.1:{port.getsockname()[1]}"
                go = "http://" + bind
                env = dict(os.environ, CAMPUS_GO_BIND=bind, CAMPUS_VISION_URL=python,
                           CAMPUS_WEB_DIR=str(ROOT / "web"), CAMPUS_DOWNLOADS_DIR=str(ROOT / "downloads"))
                cmd = [str(args.go_binary.resolve())]
                with subprocess.Popen(cmd, cwd=ROOT, env=env) as process:
                    try:
                        for _ in range(60):
                            try:
                                if request(go, "/healthz")[0] == 200:
                                    break
                            except URLError:
                                pass
                            if process.poll() is not None:
                                raise RuntimeError("Go service exited on startup")
                            time.sleep(.2)
                        else:
                            raise RuntimeError("Go health check never became ready")
                        cookie = exercise(go, python, Path(temp) / "campus.sqlite3")
                        service.shutdown()
                        service.server_close()
                        for route in ("/", "/api/home", "/api/session", "/api/community", "/api/me", "/api/agent/settings"):
                            assert request(go, route, cookie=cookie)[0] == 200
                        status, _, _ = request(go, "/api/identify", {"photo": photo("orange")}, cookie)
                        assert status == 503, status
                        print("Core browsing, login session and votes remain available with the Python worker stopped.")
                    finally:
                        process.terminate()
                        service.shutdown()


if __name__ == "__main__":
    main()
