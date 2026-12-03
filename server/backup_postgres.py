"""Back up the PostgreSQL database and its referenced media, or restore into an empty database."""

import argparse
import hashlib
import json
import os
import re
import subprocess
from pathlib import Path
from tempfile import NamedTemporaryFile, TemporaryDirectory
from zipfile import ZIP_DEFLATED, BadZipFile, ZipFile

import psycopg
from cryptography.fernet import Fernet, InvalidToken
from psycopg.conninfo import conninfo_to_dict, make_conninfo

from database import WRITE_LOCK


MEDIA_NAME = re.compile(r"[0-9a-f]{64}\.jpg")
SHA256 = re.compile(r"[0-9a-f]{64}")
MEDIA_QUERY = "SELECT image FROM frames UNION SELECT crop FROM sightings UNION SELECT image FROM thumbnails"
DATABASE_MEMBER = "campuscats.pgdump"
MANIFEST_MEMBER = "manifest.json"


def pg_tool(tool, dsn, *args):
    settings = conninfo_to_dict(dsn)
    env = os.environ.copy()
    env.pop("CAMPUS_DATABASE_URL", None)
    for option, variable in (("password", "PGPASSWORD"), ("sslpassword", "PGSSLPASSWORD")):
        if option in settings:
            env[variable] = settings.pop(option)
    result = subprocess.run(
        [tool, "--no-password", "--dbname", make_conninfo(**settings), *map(str, args)],
        env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    if result.returncode:
        raise ValueError(f"{tool} failed (exit {result.returncode}). Check the connection, permissions and client version.")


def transfer(source, output=None):
    digest = hashlib.sha256()
    while chunk := source.read(1024 * 1024):
        digest.update(chunk)
        if output is not None:
            output.write(chunk)
    return digest.hexdigest()


def copy_from_archive(archive, member, target, expected):
    with archive.open(member) as source, target.open("xb") as output:
        if transfer(source, output) != expected:
            raise ValueError(f"Backup checksum mismatch: {member}")


def copy_to_archive(archive, member, source):
    with source.open("rb") as file, archive.open(member, "w", force_zip64=True) as entry:
        return transfer(file, entry)


def agent_key_digest(db, data_dir):
    secrets = db.execute("SELECT secret FROM agent_providers").fetchall()
    if not secrets:
        return None
    try:
        key = (data_dir / "agent-key.fernet").read_bytes()
        cipher = Fernet(key)
        for (secret,) in secrets:
            cipher.decrypt(secret)
    except (InvalidToken, OSError, ValueError):
        raise ValueError("The original Agent encryption key is missing or cannot decrypt the saved settings.") from None
    return hashlib.sha256(key).hexdigest()


def write_backup(dsn, data_dir, media_dir, destination):
    if destination.exists():
        raise ValueError("Choose a new backup filename.")
    with TemporaryDirectory(prefix="campuscats-pgdump-") as scratch, NamedTemporaryFile(
        dir=destination.parent, prefix=".campuscats-backup-", delete=False,
    ) as pending:
        temporary = Path(pending.name)
        pending.close()
        dump = Path(scratch) / DATABASE_MEMBER
        try:
            with psycopg.connect(dsn, connect_timeout=5) as db, ZipFile(temporary, "w") as archive:
                db.execute("SET LOCAL lock_timeout='10s'")
                db.execute("SELECT pg_advisory_xact_lock(%s)", (WRITE_LOCK,))
                snapshot = db.execute("SELECT pg_export_snapshot()").fetchone()[0]
                media_names = sorted(name for (name,) in db.execute(MEDIA_QUERY))
                key_digest = agent_key_digest(db, data_dir)
                pg_tool("pg_dump", dsn, "--format=custom", "--no-owner", "--no-privileges",
                        "--exclude-table-data", "registration_codes",
                        "--exclude-table-data", "registration_code_requests",
                        "--snapshot", snapshot, "--file", dump)
                for name in media_names:
                    if not MEDIA_NAME.fullmatch(name):
                        raise ValueError("The database contains an invalid media filename.")
                    photo = media_dir / name
                    if photo.resolve().parent != media_dir or not photo.is_file():
                        raise ValueError(f"Missing media: {name}")
                    if copy_to_archive(archive, "media/" + name, photo) != name[:-4]:
                        raise ValueError(f"Media checksum mismatch: {name}")
                # The database and media are now fixed. Release the writer lock before packaging the dump.
                db.commit()
                archive.writestr(MANIFEST_MEMBER, json.dumps({
                    "format": 1,
                    "database_sha256": copy_to_archive(archive, DATABASE_MEMBER, dump),
                    "agent_key_sha256": key_digest,
                    "media": media_names,
                }), compress_type=ZIP_DEFLATED)
            os.link(temporary, destination)
            return len(media_names)
        finally:
            temporary.unlink(missing_ok=True)


def read_manifest(archive):
    entry = archive.getinfo(MANIFEST_MEMBER)
    if entry.file_size > 8 * 1024 * 1024:
        raise ValueError("Backup manifest is too large.")
    manifest = json.loads(archive.read(entry))
    if not isinstance(manifest, dict) or manifest.get("format") != 1:
        raise ValueError("Unsupported backup format.")
    media = manifest.get("media")
    dump_digest = manifest.get("database_sha256")
    key_digest = manifest.get("agent_key_sha256")
    if (not isinstance(media, list)
            or any(not isinstance(name, str) or not MEDIA_NAME.fullmatch(name) for name in media)
            or not isinstance(dump_digest, str) or not SHA256.fullmatch(dump_digest)
            or (key_digest is not None and (not isinstance(key_digest, str) or not SHA256.fullmatch(key_digest)))):
        raise ValueError("Invalid backup manifest.")
    expected = [DATABASE_MEMBER, MANIFEST_MEMBER, *("media/" + name for name in media)]
    if len(set(expected)) != len(expected) or sorted(expected) != sorted(archive.namelist()):
        raise ValueError("Backup entries do not match its manifest.")
    return media, dump_digest, key_digest


def restore_backup(dsn, data_dir, media_dir, source):
    if media_dir.exists() and any(media_dir.iterdir()):
        raise ValueError("Choose an empty media directory.")
    with psycopg.connect(dsn, connect_timeout=5) as db:
        db.execute("SET LOCAL lock_timeout='10s'")
        db.execute("SELECT pg_advisory_xact_lock(%s)", (WRITE_LOCK,))
        has_data = db.execute("""
            SELECT EXISTS(
                SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname NOT IN ('information_schema','pg_catalog')
                AND left(n.nspname,3) <> 'pg_' AND c.relkind IN ('r','p','m','v','S','f')
            )
        """).fetchone()[0]
        if has_data:
            raise ValueError("Choose a new PostgreSQL database before initializing the schema.")
        with ZipFile(source) as archive, TemporaryDirectory(prefix="campuscats-restore-") as scratch:
            names, dump_digest, key_digest = read_manifest(archive)
            if key_digest is not None:
                try:
                    with (data_dir / "agent-key.fernet").open("rb") as key:
                        matches = transfer(key) == key_digest
                except OSError:
                    matches = False
                if not matches:
                    raise ValueError("Place the original Agent encryption key in the target data directory.")
            dump = Path(scratch) / DATABASE_MEMBER
            copy_from_archive(archive, DATABASE_MEMBER, dump, dump_digest)
            media_dir.mkdir(parents=True, exist_ok=True)
            with TemporaryDirectory(dir=media_dir, prefix=".restore-") as staging:
                photos = Path(staging)
                for name in names:
                    copy_from_archive(archive, "media/" + name, photos / name, name[:-4])
                    (photos / name).chmod(0o640)
                for name in names:
                    os.link(photos / name, media_dir / name)
            # Keep valid media available if the database connection is lost at commit.
            pg_tool("pg_restore", dsn, "--exit-on-error", "--single-transaction", "--no-owner",
                    "--no-privileges", dump)
            restored = {name for (name,) in db.execute(MEDIA_QUERY)}
            if restored != set(names):
                raise ValueError("Restored media references differ from the backup manifest.")
            return len(names)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("save", "restore"))
    parser.add_argument("--data-dir", type=Path, default=os.getenv("CAMPUS_DATA_DIR"))
    parser.add_argument("--media-dir", type=Path, default=os.getenv("CAMPUS_MEDIA_DIR"))
    parser.add_argument("archive", type=Path)
    args = parser.parse_args()
    dsn = os.getenv("CAMPUS_DATABASE_URL")
    if not dsn or args.data_dir is None:
        parser.error("Set CAMPUS_DATABASE_URL and provide a data directory.")
    operation = write_backup if args.operation == "save" else restore_backup
    data_dir = args.data_dir.resolve()
    media_dir = (args.media_dir or data_dir / "media").resolve()
    try:
        count = operation(dsn, data_dir, media_dir, args.archive.resolve())
    except psycopg.Error as error:
        parser.exit(1, f"PostgreSQL operation failed (SQLSTATE {error.sqlstate or 'connection error'}).\n")
    except (BadZipFile, KeyError, ValueError, OSError) as error:
        parser.exit(1, f"{error}\n")
    print(f"Verified {count} media files.")


if __name__ == "__main__":
    main()
