"""Register through a mocked mail transport and verify profile privacy boundaries."""
import base64
import io
import json
import os
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from PIL import Image

from app import App
from catalog import connect


class RegistrationProfilesTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.addCleanup(patch.stopall)
        patch.dict(os.environ, {
            "CAMPUS_SMTP_HOST": "smtp.example.test", "CAMPUS_SMTP_PORT": "465", "CAMPUS_SMTP_SECURITY": "tls",
            "CAMPUS_SMTP_USER": "campus@example.test", "CAMPUS_SMTP_PASSWORD": "example-no-network",
            "CAMPUS_REGISTRATION_CODE_KEY": "test-registration-code-secret-is-not-production",
        }).start()
        self.mail = patch("registration.smtplib.SMTP_SSL").start().return_value
        self.app = App(Path(folder.name), None)

    def call(self, path, payload=None, cookie="", expected=200):
        raw = json.dumps(payload).encode() if payload is not None else b""
        env = {"REQUEST_METHOD": "POST" if payload is not None else "GET", "PATH_INFO": path,
               "wsgi.input": io.BytesIO(raw), "CONTENT_LENGTH": str(len(raw)), "CONTENT_TYPE": "application/json",
               "HTTP_COOKIE": cookie, "REMOTE_ADDR": "127.0.0.1", "HTTP_HOST": "localhost"}
        reply = {}

        def start(status, headers):
            reply.update(code=int(status[:3]), headers=dict(headers))

        content = b"".join(self.app(env, start))
        self.assertIn(reply["code"], expected if isinstance(expected, tuple) else (expected,), (path, content[:300]))
        return (json.loads(content) if "json" in reply["headers"]["Content-Type"] else content), reply["headers"]

    def send(self, email, code=123456):
        with patch("registration.secrets.randbelow", return_value=code):
            result, _ = self.call("/api/register/code", {"email": email})
        self.assertEqual(result, {"ok": True, "retry_after": 60})

    def credentials(self, email, code="123456"):
        return {"email": email, "password": "local-test-password", "nickname": "琴园观察员", "verification_code": code}

    def register(self, email):
        self.send(email)
        _, headers = self.call("/api/register", self.credentials(email))
        return headers["Set-Cookie"].split(";")[0]

    def test_signup_code_rate_expiration_and_replay(self):
        address = "observer@example.test"
        self.call("/api/register", dict(self.credentials(address), verification_code=""), expected=400)
        self.send(address.upper())
        self.assertIn("123456", self.mail.send_message.call_args.args[0].get_content())
        self.assertEqual(self.mail.send_message.call_args.kwargs["to_addrs"], [address])
        self.call("/api/register/code", {"email": address}, expected=429)
        with closing(connect(self.app.db_path)) as db, db:
            self.assertNotIn("123456", db.execute("SELECT code_digest FROM registration_codes").fetchone()[0])
        for _ in range(5):
            self.call("/api/register", self.credentials(address, "000000"), expected=400)
        self.call("/api/register", self.credentials(address), expected=400)
        with closing(connect(self.app.db_path)) as db, db:
            db.execute("UPDATE registration_code_requests SET requested_at=0")
        self.send(address, 654321)
        self.call("/api/register", self.credentials(address), expected=400)
        with closing(connect(self.app.db_path)) as db, db:
            db.execute("UPDATE registration_code_requests SET requested_at=0")
            db.execute("UPDATE registration_codes SET expires_at=0")
        self.call("/api/register", self.credentials(address, "654321"), expected=400)
        self.send(address, 987654)
        self.call("/api/register", self.credentials(address, "987654"))
        self.call("/api/register", self.credentials(address, "987654"), expected=400)
        self.send(address)
        self.assertEqual(self.mail.send_message.call_count, 3)

    def test_mail_failure_preserves_previously_issued_code_and_login(self):
        address = "observer@example.test"
        self.send(address)
        with closing(connect(self.app.db_path)) as db, db:
            db.execute("UPDATE registration_code_requests SET requested_at=0")
        self.mail.send_message.side_effect = OSError("fixture-no-network")
        self.call("/api/register/code", {"email": address}, expected=503)
        self.call("/api/register", self.credentials(address))
        with patch.dict(os.environ, {"CAMPUS_REGISTRATION_CODE_KEY": "", "CAMPUS_SMTP_PASSWORD": ""}):
            self.call("/api/register/code", {"email": "other@example.test"}, expected=503)
            self.call("/api/login", self.credentials(address))

    def test_code_registers_only_once_when_requests_race(self):
        address = "observer@example.test"
        self.send(address)
        with ThreadPoolExecutor(2) as pool:
            replies = list(pool.map(lambda _: self.call("/api/register", self.credentials(address), expected=(200, 400)), range(2)))
        self.assertEqual(sum("Set-Cookie" in headers for _, headers in replies), 1)

    def test_profile_avatar_and_revocable_sharing(self):
        owner = self.register("observer@example.test")
        viewer = self.register("visitor@example.test")
        home, _ = self.call("/api/me", cookie=owner)
        self.assertEqual([item["id"] for item in home["badge_catalog"]], ["finder", "namer", "witness"])
        self.assertFalse(any(item["unlocked"] for item in home["badge_catalog"]))
        self.assertEqual(home["badges"], [])
        self.assertIsNone(home["profile"]["share_token"])
        own, _ = self.call("/api/me/avatar", {"preset": "avatar-18"}, owner)
        self.assertEqual(own["profile"]["avatar_preset"], "avatar-18")
        picture = io.BytesIO()
        Image.new("RGB", (342, 217), "orange").save(picture, "PNG")
        image = "data:image/png;base64," + base64.b64encode(picture.getvalue()).decode()
        self.call("/api/me/avatar", {"image": image}, owner)
        self.call("/api/me/avatar", {"image": "data:image/png;base64,AAAA"}, owner, 400)
        content, _ = self.call("/api/me/avatar", cookie=owner)
        with Image.open(io.BytesIO(content)) as saved:
            self.assertEqual((saved.format, saved.size), ("JPEG", (256, 256)))
            self.assertFalse(saved.getexif())
        self.call("/api/me/avatar", cookie=viewer, expected=404)
        own, _ = self.call("/api/me/profile", {"bio": "我在校园记录猫咪。", "share": True}, owner)
        token = own["profile"]["share_token"]
        path = f"/api/profiles/{token}"
        self.call(path, expected=401)
        shared, _ = self.call(path, cookie=viewer)
        self.assertEqual(set(shared), {"profile", "badges"})
        self.assertEqual(set(shared["profile"]), {"nickname", "bio", "avatar_preset", "avatar_url"})
        self.assertEqual(self.call(path + "/avatar", cookie=viewer)[0], content)
        self.call("/api/me/profile", {"share": False}, owner)
        self.call(path, cookie=viewer, expected=404)
        self.call(path + "/avatar", cookie=viewer, expected=404)
        renewed, _ = self.call("/api/me/profile", {"share": True}, owner)
        self.assertNotEqual(renewed["profile"]["share_token"], token)
        self.call("/api/me/avatar", {"remove": True}, owner)
        self.call("/api/me/avatar", cookie=owner, expected=404)
        self.call("/api/account/delete", {"password": "local-test-password"}, owner)
        self.call(f"/api/profiles/{renewed['profile']['share_token']}", cookie=viewer, expected=404)
