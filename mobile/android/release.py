"""Describe a signed APK for in-app updates."""
import argparse
import hashlib
import json
import re
import subprocess
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
APK = ROOT / "downloads/CampusCats-Android.apk"
METADATA = APK.with_name("android-release.json")
VERSION_PROPERTIES = ROOT / "mobile/android/gradle.properties"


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


def verify_source_version(candidate):
    source = VERSION_PROPERTIES.read_text(encoding="utf-8")
    code = re.search(r"^campusVersionCode=([1-9][0-9]*)$", source, re.M)
    name = re.search(r"^campusVersionName=(\S+)$", source, re.M)
    if code is None or name is None:
        raise ValueError("Configure the native APK version in mobile/android/gradle.properties.")
    if (candidate["version_code"], candidate["version_name"]) != (int(code[1]), name[1]):
        raise ValueError("APK version does not match mobile/android/gradle.properties.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-tools", type=Path, required=True)
    operation = parser.add_mutually_exclusive_group()
    operation.add_argument("--publish", type=Path, help="Promote a new signed APK and write its metadata.")
    operation.add_argument("--verify-candidate", type=Path, help="Verify a signed upgrade APK without publishing.")
    operation.add_argument("--tag", help="Require the published APK version to match this release tag.")
    args = parser.parse_args()
    try:
        published = describe(APK, args.build_tools)
        if json.loads(METADATA.read_text(encoding="utf-8")) != published:
            raise ValueError("Published APK and update metadata do not match.")
        candidate_path = args.verify_candidate or args.publish
        if candidate_path is None:
            if args.tag is not None and args.tag != "v" + published["version_name"]:
                raise ValueError("Git tag does not match the published Android APK version.")
            print(f"Verified Android {published['version_name']} ({published['version_code']}).")
            return
        candidate = describe(candidate_path, args.build_tools)
        verify_source_version(candidate)
        if candidate == published and args.publish is not None:
            print("APK and update metadata are already published.")
            return
        if candidate["version_code"] <= published["version_code"]:
            raise ValueError("The candidate versionCode must be greater than the published version.")
        if args.verify_candidate is not None:
            print(f"Verified candidate Android {candidate['version_name']} ({candidate['version_code']}).")
            return
        apk_temp = APK.with_suffix(".tmp")
        metadata_temp = METADATA.with_suffix(".tmp")
        apk_temp.write_bytes(candidate_path.read_bytes())
        metadata_temp.write_text(json.dumps(candidate, indent=2) + "\n", encoding="utf-8")
        apk_temp.replace(APK)
        metadata_temp.replace(METADATA)
        print(f"Prepared Android {candidate['version_name']} ({candidate['version_code']}).")
    except (OSError, subprocess.CalledProcessError, ValueError) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
