"""Describe a signed APK for in-app updates."""
import argparse
import hashlib
import json
import os
import re
import struct
import subprocess
import tempfile
import zipfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
APK = ROOT / "downloads/CampusCats-Android.apk"
METADATA = APK.with_name("android-release.json")
VERSION_PROPERTIES = ROOT / "mobile/android/gradle.properties"
SIGNER = ROOT / "server/android-release-signer.txt"
VERSION = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+")
HASH = re.compile(r"[0-9a-f]{64}")


def apk_hash(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_metadata(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    if (not isinstance(data, dict)
            or set(data) != {"version_code", "version_name", "signer_sha256", "apk_sha256"}
            or type(data["version_code"]) is not int or data["version_code"] < 1
            or not isinstance(data["version_name"], str) or not VERSION.fullmatch(data["version_name"])
            or data["signer_sha256"] != SIGNER.read_text(encoding="ascii").strip()
            or not isinstance(data["apk_sha256"], str) or not HASH.fullmatch(data["apk_sha256"])):
        raise ValueError("Invalid Android update metadata.")
    return data


def tool_path(tools, name):
    program = tools / name
    for suffix in (".exe", ".bat"):
        if program.with_suffix(suffix).is_file():
            return program.with_suffix(suffix)
    return program


def verify_native_layout(apk, tools):
    """Check the mapping alignment of every 64-bit native library in an APK."""
    subprocess.run([str(tool_path(tools, "zipalign")), "-c", "-P", "16", "4", str(apk)], check=True)
    with zipfile.ZipFile(apk) as contents:
        names = [
            name for name in contents.namelist()
            if re.fullmatch(r"lib/(?:arm64-v8a|x86_64)/[^/]+\.so", name)
        ]
        if not any(name.startswith("lib/arm64-v8a/") for name in names):
            raise ValueError("APK is missing the arm64-v8a native libraries.")
        for name in names:
            # An ELF64 little-endian program header is 56 bytes long. This is
            # the format of the arm64-v8a and x86_64 libraries packaged here.
            with contents.open(name) as binary:
                header = binary.read(64)
                if len(header) != 64 or header[:6] != b"\x7fELF\x02\x01":
                    raise ValueError(f"Invalid ELF64 library: {name}")
                program_offset = struct.unpack_from("<Q", header, 32)[0]
                entry_size, count = struct.unpack_from("<HH", header, 54)
                if program_offset < 64 or entry_size != 56 or count == 0:
                    raise ValueError(f"Invalid ELF program header: {name}")
                binary.seek(program_offset)
                has_load = False
                for _ in range(count):
                    entry = binary.read(entry_size)
                    if len(entry) != entry_size:
                        raise ValueError(f"Truncated ELF program header: {name}")
                    kind, _, offset, address, _, _, _, alignment = struct.unpack("<IIQQQQQQ", entry)
                    if kind == 1:  # PT_LOAD
                        has_load = True
                        if alignment < 16384 or (address - offset) % 16384:
                            raise ValueError(f"Native library is not 16 KB aligned: {name} (0x{alignment:x}).")
                if not has_load:
                    raise ValueError(f"No loadable segments in ELF library: {name}")


def describe(apk, tools):
    def run(tool, *args):
        return subprocess.check_output([str(tool_path(tools, tool)), *args], encoding="utf-8", errors="replace")

    certificate = run("apksigner", "verify", "--print-certs", str(apk))
    signers = {value.lower() for value in
               re.findall(r"Signer.*certificate SHA-256 digest:\s*([0-9a-fA-F]{64})", certificate)}
    expected = SIGNER.read_text(encoding="ascii").strip()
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
        "apk_sha256": apk_hash(apk),
    }


def verify_source_version(candidate):
    source = VERSION_PROPERTIES.read_text(encoding="utf-8")
    code = re.search(r"^campusVersionCode=([1-9][0-9]*)$", source, re.M)
    name = re.search(r"^campusVersionName=(\S+)$", source, re.M)
    if code is None or name is None:
        raise ValueError("Configure the native APK version in mobile/android/gradle.properties.")
    if (candidate["version_code"], candidate["version_name"]) != (int(code[1]), name[1]):
        raise ValueError("APK version does not match mobile/android/gradle.properties.")


def verify_release_asset(repository, expected, tools, *, require_manifest=False):
    if not repository:
        raise ValueError("Provide --github-repository to verify the official Release attachment.")
    tag = f"v{expected['version_name']}"
    state = json.loads(subprocess.check_output([
        "gh", "release", "view", tag, "--repo", repository,
        "--json", "tagName,isDraft,isPrerelease",
    ], encoding="utf-8"))
    if state != {"tagName": tag, "isDraft": False, "isPrerelease": False}:
        raise ValueError(f"Expected a public, stable Release at {tag}.")
    with tempfile.TemporaryDirectory(prefix="campuscats-release-") as folder:
        patterns = ["--pattern", APK.name]
        if require_manifest:
            patterns += ["--pattern", METADATA.name]
        subprocess.run([
            "gh", "release", "download", tag, "--repo", repository, "--dir", folder, *patterns,
        ], check=True)
        if describe(Path(folder) / APK.name, tools) != expected:
            raise ValueError(f"Release asset at {tag} does not match Android update metadata.")
        if require_manifest and read_metadata(Path(folder) / METADATA.name) != expected:
            raise ValueError(f"Release manifest at {tag} does not match the verified Android APK.")


def verify_baseline(published, args):
    path = args.baseline_apk
    if path is None and APK.is_file() and apk_hash(APK) == published["apk_sha256"]:
        path = APK
    if path is not None:
        if describe(path, args.build_tools) != published:
            raise ValueError("Published APK and update metadata do not match.")
    else:
        verify_release_asset(args.github_repository, published, args.build_tools)


def write_metadata(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + ".tmp")
    temporary.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-tools", type=Path, required=True)
    operation = parser.add_mutually_exclusive_group()
    operation.add_argument("--publish", type=Path, help="Verify the public Release attachment and update metadata.")
    operation.add_argument("--verify-candidate", type=Path, help="Verify a signed upgrade APK without publishing.")
    operation.add_argument("--check-native", type=Path, help="Check 16 KB alignment of a local APK, including unsigned builds.")
    operation.add_argument("--tag", help="Require the published APK version to match this release tag.")
    parser.add_argument("--baseline-apk", type=Path, help="Use this copy to verify the existing public APK.")
    parser.add_argument("--github-repository", default=os.environ.get("GITHUB_REPOSITORY"))
    parser.add_argument("--candidate-manifest", type=Path, help="Require the signed artifact metadata to match.")
    parser.add_argument("--write-candidate-manifest", type=Path, help="Export a verified signed artifact manifest.")
    parser.add_argument("--prerelease-tag", help="Verify a test Release tag for the supplied signed APK.")
    args = parser.parse_args()
    if args.prerelease_tag and args.verify_candidate is None:
        parser.error("--prerelease-tag requires --verify-candidate.")
    if args.write_candidate_manifest and args.verify_candidate is None:
        parser.error("--write-candidate-manifest requires --verify-candidate.")
    try:
        if args.check_native is not None:
            verify_native_layout(args.check_native, args.build_tools)
            print("APK native libraries support 16 KB alignment.")
            return
        published = read_metadata(METADATA)
        verify_baseline(published, args)
        candidate_path = args.verify_candidate or args.publish
        if candidate_path is None:
            if args.tag is not None and args.tag != "v" + published["version_name"]:
                raise ValueError("Git tag does not match the published Android APK version.")
            print(f"Verified Android {published['version_name']} ({published['version_code']}).")
            return
        candidate = describe(candidate_path, args.build_tools)
        verify_source_version(candidate)
        verify_native_layout(candidate_path, args.build_tools)
        if not VERSION.fullmatch(candidate["version_name"]):
            raise ValueError("Use a numeric MAJOR.MINOR.PATCH Android version name.")
        if args.candidate_manifest is not None and read_metadata(args.candidate_manifest) != candidate:
            raise ValueError("The signed APK does not match its artifact manifest.")
        if args.prerelease_tag:
            version = re.escape(candidate["version_name"])
            if not re.fullmatch(rf"v{version}-test\.[A-Za-z0-9]{{1,32}}", args.prerelease_tag):
                raise ValueError("Use v<APK version>-test.<id> as the prerelease tag.")
            if candidate["version_code"] <= published["version_code"]:
                raise ValueError("The prerelease versionCode must be greater than the published version.")
        elif candidate != published:
            if candidate["version_code"] <= published["version_code"]:
                raise ValueError("The candidate versionCode must be greater than the published version.")
            if candidate["version_name"] == published["version_name"]:
                raise ValueError("A different APK requires a new version name.")
        if candidate == published and args.publish is not None:
            verify_release_asset(args.github_repository, candidate, args.build_tools, require_manifest=True)
            print("APK and update metadata are already published.")
            return
        if args.verify_candidate is not None:
            if args.write_candidate_manifest is not None:
                write_metadata(args.write_candidate_manifest, candidate)
            print(f"Verified candidate Android {candidate['version_name']} ({candidate['version_code']}).")
            return
        verify_release_asset(args.github_repository, candidate, args.build_tools, require_manifest=True)
        write_metadata(METADATA, candidate)
        print(f"Updated metadata for Android {candidate['version_name']} ({candidate['version_code']}).")
    except (OSError, subprocess.CalledProcessError, ValueError, zipfile.BadZipFile) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
