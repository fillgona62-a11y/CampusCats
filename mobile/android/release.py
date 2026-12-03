"""Describe a signed APK for in-app updates."""
import argparse
import hashlib
import json
import re
import subprocess
from pathlib import Path
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[2]
APK = ROOT / "downloads/CampusCats-Android.apk"
METADATA = APK.with_name("android-release.json")
ANDROID = "{http://schemas.android.com/apk/res/android}"


def describe(apk, tools):
    def run(tool, *args):
        program = tools / tool
        for suffix in (".exe", ".bat"):
            if program.with_suffix(suffix).is_file():
                program = program.with_suffix(suffix)
                break
        return subprocess.check_output([str(program), *args], encoding="utf-8", errors="replace")

    certificate = run("apksigner", "verify", "--print-certs", str(apk))
    signers = {value.lower() for value in
               re.findall(r"Signer.*certificate SHA-256 digest:\s*([0-9a-fA-F]{64})", certificate)}
    expected = (ROOT / "server/android-release-signer.txt").read_text(encoding="ascii").strip()
    if signers != {expected}:
        raise ValueError("APK is not signed with the CampusCats release certificate.")
    badging = run("aapt", "dump", "badging", str(apk))
    package = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    if package is None or package[1] != "campus.cats":
        raise ValueError("APK package must be campus.cats.")
    return {
        "version_code": int(package[2]),
        "version_name": package[3],
        "signer_sha256": expected,
        "apk_sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-tools", type=Path, required=True)
    operation = parser.add_mutually_exclusive_group()
    operation.add_argument("--publish", type=Path, help="Promote a new signed APK and write its metadata.")
    operation.add_argument("--verify-candidate", type=Path, help="Verify a signed upgrade APK without publishing.")
    operation.add_argument("--require-current", action="store_true", help="Require the manifest version to be published.")
    operation.add_argument("--tag", help="Require the published APK version to match this release tag.")
    args = parser.parse_args()
    try:
        published = describe(APK, args.build_tools)
        if METADATA.is_file() and json.loads(METADATA.read_text(encoding="utf-8")) != published:
            raise ValueError("Published APK and update metadata do not match.")
        if args.verify_candidate is not None:
            candidate = describe(args.verify_candidate, args.build_tools)
            if candidate["version_code"] <= published["version_code"]:
                raise ValueError("The candidate versionCode must be greater than the published version.")
            print(f"Verified candidate Android {candidate['version_name']} ({candidate['version_code']}).")
            return
        if args.publish is None:
            if not METADATA.is_file():
                raise ValueError("Published update metadata is missing.")
            if args.require_current:
                manifest = ElementTree.parse(ROOT / "mobile/android/AndroidManifest.xml").getroot()
                if (published["version_code"], published["version_name"]) != (
                        int(manifest.attrib[ANDROID + "versionCode"]), manifest.attrib[ANDROID + "versionName"]):
                    raise ValueError("The manifest version needs a published APK or the configured release signing key.")
            if args.tag is not None and args.tag != "v" + published["version_name"]:
                raise ValueError("Git tag does not match the published Android APK version.")
            print(f"Verified Android {published['version_name']} ({published['version_code']}).")
            return
        candidate = describe(args.publish, args.build_tools)
        manifest = ElementTree.parse(ROOT / "mobile/android/AndroidManifest.xml").getroot()
        if (candidate["version_code"], candidate["version_name"]) != (
                int(manifest.attrib[ANDROID + "versionCode"]), manifest.attrib[ANDROID + "versionName"]):
            raise ValueError("APK version does not match AndroidManifest.xml.")
        if candidate["version_code"] == published["version_code"]:
            if candidate["version_name"] != published["version_name"]:
                raise ValueError("Increment versionCode when changing versionName.")
            print("Android version already published. Increment versionCode for the next release.")
            return
        if candidate["version_code"] < published["version_code"]:
            raise ValueError("APK versionCode cannot decrease.")
        apk_temp = APK.with_suffix(".tmp")
        metadata_temp = METADATA.with_suffix(".tmp")
        apk_temp.write_bytes(args.publish.read_bytes())
        metadata_temp.write_text(json.dumps(candidate, indent=2) + "\n", encoding="utf-8")
        apk_temp.replace(APK)
        metadata_temp.replace(METADATA)
        print(f"Prepared Android {candidate['version_name']} ({candidate['version_code']}).")
    except (OSError, subprocess.CalledProcessError, ValueError) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
