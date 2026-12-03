"""Place a verified GitHub Release APK into an inactive deployment directory."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile
from urllib.error import URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


ASSET = "CampusCats-Android.apk"
MANIFEST = "android-release.json"
RELEASES = "https://github.com/fillgona62-a11y/CampusCats/releases/download"
RELEASE_HOSTS = {"github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"}
MAX_BYTES = 250 * 1024 * 1024
LIVE_RELEASE = Path("/srv/campuscats/current")


class ReleaseRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        target = urlsplit(newurl)
        if (target.scheme != "https" or target.hostname not in RELEASE_HOSTS
                or target.port not in (None, 443) or target.username or target.password):
            raise ValueError("GitHub Release redirected outside the approved download hosts")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def read_release(manifest, signer_path, tag):
    raw = manifest.read_bytes()
    release = json.loads(raw)
    if not isinstance(release, dict):
        raise ValueError("Android release manifest must be an object")
    version, code = release.get("version_name"), release.get("version_code")
    digest, signer = release.get("apk_sha256"), release.get("signer_sha256")
    if (not isinstance(version, str) or not re.fullmatch(r"[0-9]{1,9}(\.[0-9]{1,9}){2}", version)
            or type(code) is not int or not 0 < code <= 2_100_000_000
            or not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest)
            or not isinstance(signer, str) or not re.fullmatch(r"[0-9a-f]{64}", signer)
            or signer != signer_path.read_text(encoding="ascii").strip()):
        raise ValueError("Invalid Android release manifest or signer fingerprint")
    official = "v" + version
    if tag is not None and not re.fullmatch(re.escape(official) + r"-test\.[A-Za-z0-9]{1,32}", tag):
        raise ValueError("Prerelease tag must match the manifest version and use v<version>-test.<id>")
    return tag or official, digest, raw


def download_apk(url, output):
    request = Request(url, headers={"User-Agent": "CampusCats deployment", "Accept": "application/octet-stream"})
    digest = hashlib.sha256()
    size = 0
    with build_opener(ReleaseRedirect()).open(request, timeout=30) as response:
        if response.status != 200:
            raise ValueError("GitHub Release asset did not return HTTP 200")
        while chunk := response.read(256 * 1024):
            size += len(chunk)
            if size > MAX_BYTES:
                raise ValueError("GitHub Release APK exceeds the download size limit")
            digest.update(chunk)
            output.write(chunk)
    return digest.hexdigest()


def fetch_release(root, manifest_override=None, tag=None):
    root = root.resolve(strict=True)
    if root == LIVE_RELEASE.resolve():
        raise ValueError("Select an inactive release directory")
    downloads = root / "downloads"
    if downloads.is_symlink() or not downloads.is_dir():
        raise ValueError("The release directory must have a regular downloads directory")
    manifest = downloads / MANIFEST
    if any(path.is_symlink() or (path.exists() and not path.is_file()) for path in (downloads / ASSET, manifest)):
        raise ValueError("The APK and its manifest must be regular files")
    signer_path = root / "server/android-release-signer.txt"
    release_tag, expected, raw = read_release(manifest_override or manifest, signer_path, tag)
    with tempfile.TemporaryDirectory(dir=downloads, prefix=".android-release-") as temporary:
        staging = Path(temporary)
        apk = staging / ASSET
        with apk.open("wb") as output:
            actual = download_apk(f"{RELEASES}/{release_tag}/{ASSET}", output)
        if actual != expected:
            raise ValueError("APK SHA-256 does not match the release manifest")
        apk.chmod(0o644)
        if manifest_override is not None:
            staged_manifest = staging / MANIFEST
            staged_manifest.write_bytes(raw)
            staged_manifest.chmod(0o644)
        os.replace(apk, downloads / ASSET)
        if manifest_override is not None:
            os.replace(staged_manifest, manifest)
    return downloads / ASSET


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("release_directory", type=Path)
    parser.add_argument("--manifest", type=Path, help="verified manifest for this staged build")
    parser.add_argument("--tag", help="prerelease tag with the same version, such as v0.7.3-test.1")
    args = parser.parse_args()
    try:
        apk = fetch_release(args.release_directory, args.manifest, args.tag)
    except URLError as error:
        parser.exit(1, f"GitHub Release download failed: {type(error.reason).__name__}\n")
    except (OSError, ValueError) as error:
        parser.exit(1, f"Could not stage Android APK: {error}\n")
    print(f"Verified APK staged at {apk}")


if __name__ == "__main__":
    main()
