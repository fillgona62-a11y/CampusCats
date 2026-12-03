import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).resolve().parents[1] / "deploy" / "fetch-android-apk.py"
SPEC = importlib.util.spec_from_file_location("fetch_android_apk", SCRIPT)
fetch = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fetch)


class Asset(io.BytesIO):
    status = 200


class FetchAndroidAPKTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.downloads = self.root / "downloads"
        self.downloads.mkdir()
        server = self.root / "server"
        server.mkdir()
        self.signer = "f" * 64
        (server / "android-release-signer.txt").write_text(self.signer, encoding="ascii")
        self.apk = self.downloads / fetch.ASSET
        self.manifest = self.downloads / fetch.MANIFEST
        self.release = b"staged release bytes"
        self.manifest.write_text(json.dumps(self.metadata(self.release)), encoding="utf-8")

    def metadata(self, data):
        return {"version_name": "0.7.2", "version_code": 18, "signer_sha256": self.signer,
                "apk_sha256": hashlib.sha256(data).hexdigest()}

    def test_fetches_official_release_and_replaces_apk_after_validation(self):
        self.apk.write_bytes(b"old package")
        with patch.object(fetch, "build_opener") as opener:
            opener.return_value.open.return_value = Asset(self.release)
            self.assertEqual(fetch.fetch_release(self.root), self.apk)
            request = opener.return_value.open.call_args.args[0]
            self.assertEqual(request.full_url, f"{fetch.RELEASES}/v0.7.2/{fetch.ASSET}")
        self.assertEqual(self.apk.read_bytes(), self.release)

    def test_prerelease_requires_matching_version_and_preserves_old_files_on_bad_hash(self):
        self.apk.write_bytes(self.release)
        original = self.manifest.read_bytes()
        preview = self.root / "preview.json"
        preview_content = b"preview package"
        preview.write_text(json.dumps(self.metadata(preview_content)), encoding="utf-8")
        with patch.object(fetch, "build_opener") as opener:
            with self.assertRaisesRegex(ValueError, "must match"):
                fetch.fetch_release(self.root, preview, "v0.7.1-test.1")
            opener.assert_not_called()
            opener.return_value.open.return_value = Asset(b"wrong file")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                fetch.fetch_release(self.root, preview, "v0.7.2-test.1")
            self.assertEqual(self.manifest.read_bytes(), original)
            self.assertEqual(self.apk.read_bytes(), self.release)
            opener.return_value.open.return_value = Asset(preview_content)
            fetch.fetch_release(self.root, preview, "v0.7.2-test.1")
        self.assertEqual(self.apk.read_bytes(), preview_content)
        self.assertEqual(self.manifest.read_bytes(), preview.read_bytes())
        self.assertCountEqual(self.downloads.iterdir(), [self.apk, self.manifest])
