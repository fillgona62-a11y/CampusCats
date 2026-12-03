"""Verify and import the full CampusCats SQLite database into an isolated PostgreSQL database."""

import argparse
import hashlib
import json
import os
import re
import sqlite3
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory

import psycopg
from cryptography.fernet import Fernet, InvalidToken
from psycopg import sql

from accounts import ensure_admin
from catalog import migrate
from database import WRITE_LOCK, PostgresConnection


HERE = Path(__file__).resolve().parent
TABLES = (
    "users", "user_profiles", "sessions", "throttle", "photo_reviews", "cats", "campus_areas",
    "cat_favorites", "frames", "sightings", "community_topics", "community_votes",
    "community_notifications", "spot_checks", "thumbnails", "auto_identity",
    "aliases", "audit", "agent_providers",
)
IDENTITIES = ("users", "cats", "frames", "sightings", "community_votes", "spot_checks", "aliases", "audit")


def encoded_digest(rows):
    def blob(value):
        if isinstance(value, bytes):
            return {"__binary__": value.hex()}
        raise TypeError(f"Unsupported value type: {type(value).__name__}")

    hashes = [
        hashlib.sha256(json.dumps(list(row), default=blob, separators=(",", ":")).encode()).digest()
        for row in rows
    ]
    return len(hashes), hashlib.sha256(b"".join(sorted(hashes))).hexdigest()


def verify_assets(snapshot, media_dir, agent_key):
    media_dir = media_dir.resolve()
    media_files = snapshot.execute(
        "SELECT image FROM frames UNION SELECT crop FROM sightings UNION SELECT image FROM thumbnails"
    )
    count = 0
    for (filename,) in media_files:
        if not re.fullmatch(r"[0-9a-f]{64}\.jpg", filename):
            raise ValueError("SQLite snapshot contains an invalid media name")
        source = media_dir / filename
        if source.resolve().parent != media_dir or not source.is_file():
            raise ValueError(f"Missing media: {filename}")
        if hashlib.sha256(source.read_bytes()).hexdigest() != filename[:-4]:
            raise ValueError(f"Media checksum mismatch: {filename}")
        count += 1

    secrets = snapshot.execute("SELECT secret FROM agent_providers").fetchall()
    if secrets:
        try:
            cipher = Fernet(agent_key.read_bytes())
            for (secret,) in secrets:
                cipher.decrypt(secret)
        except (InvalidToken, OSError, ValueError):
            raise ValueError("Original Agent encryption key could not decrypt the imported settings") from None
    return count


def capture_sqlite(source_path, destination):
    destination.row_factory = sqlite3.Row
    with closing(sqlite3.connect(source_path.resolve().as_uri() + "?mode=ro", uri=True)) as source:
        source.backup(destination)
    if destination.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
        raise ValueError("SQLite snapshot failed its integrity check")
    destination.executescript((HERE / "schema.sql").read_text(encoding="utf-8"))
    migrate(destination)
    destination.commit()
    if destination.execute("PRAGMA foreign_key_check").fetchone():
        raise ValueError("SQLite snapshot has broken foreign keys")


def initialize(db):
    db.execute((HERE / "schema_postgres.sql").read_text(encoding="utf-8"))
    db.execute("""
        CREATE TABLE IF NOT EXISTS campus_sqlite_import (
            singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK(singleton),
            fingerprint TEXT NOT NULL
        )
    """)


def import_rows(snapshot, db):
    columns = {table: [row[1] for row in snapshot.execute(f"PRAGMA table_info({table})")] for table in TABLES}
    expected = {table: encoded_digest(snapshot.execute(f"SELECT * FROM {table}")) for table in TABLES}
    history = {name: seq for name, seq in snapshot.execute("SELECT name,seq FROM sqlite_sequence")}
    next_ids = {
        table: max(0, snapshot.execute(f"SELECT COALESCE(MAX(id),0) FROM {table}").fetchone()[0],
                   history.get(table, 0)) + 1
        for table in IDENTITIES
    }
    fingerprint = hashlib.sha256(json.dumps([expected, next_ids], sort_keys=True).encode()).hexdigest()
    db.execute("SELECT pg_advisory_xact_lock(%s)", (WRITE_LOCK,))
    initialize(db)
    imported = db.execute("SELECT fingerprint FROM campus_sqlite_import WHERE singleton").fetchone()
    if imported and imported[0] != fingerprint:
        raise ValueError("PostgreSQL already holds a different snapshot. Use a fresh database.")
    if not imported:
        for table in TABLES:
            if db.execute(sql.SQL("SELECT 1 FROM {} LIMIT 1").format(sql.Identifier(table))).fetchone():
                raise ValueError("PostgreSQL already contains application data. Use a fresh database.")

        # Historical votes can have closed deadlines, while their option and ownership constraints still apply.
        db.execute("ALTER TABLE community_votes DISABLE TRIGGER campus_vote_open")
        for table in TABLES:
            copy = sql.SQL("COPY {} ({}) FROM STDIN").format(
                sql.Identifier(table), sql.SQL(",").join(map(sql.Identifier, columns[table]))
            )
            with db.cursor().copy(copy) as stream:
                for row in snapshot.execute(f"SELECT * FROM {table}"):
                    stream.write_row(row)
        db.execute("ALTER TABLE community_votes ENABLE TRIGGER campus_vote_open")

        for table, next_id in next_ids.items():
            # ALTER SEQUENCE RESTART rolls back atomically with the data if the import is interrupted.
            seq = db.execute("SELECT pg_get_serial_sequence(%s, 'id')::regclass::oid", (table,)).fetchone()[0]
            schema, name = db.execute("""
                SELECT n.nspname, c.relname FROM pg_class c
                JOIN pg_namespace n ON n.oid=c.relnamespace WHERE c.oid=%s
            """, (seq,)).fetchone()
            db.execute(sql.SQL("ALTER SEQUENCE {} RESTART WITH {}").format(
                sql.Identifier(schema, name), sql.Literal(next_id)
            ))
        db.execute("INSERT INTO campus_sqlite_import(fingerprint) VALUES(%s)", (fingerprint,))

    for table in TABLES:
        query = sql.SQL("SELECT {} FROM {}").format(
            sql.SQL(",").join(map(sql.Identifier, columns[table])), sql.Identifier(table)
        )
        if encoded_digest(db.execute(query)) != expected[table]:
            raise ValueError(f"PostgreSQL row content differs from the source snapshot: {table}")
    return {"tables": {table: count for table, (count, _) in expected.items()},
            "already_imported": bool(imported)}


def migrate_sqlite(source, media_dir, agent_key, dsn, *, apply=False):
    with TemporaryDirectory(prefix="campuscats-import-") as work:
        with closing(sqlite3.connect(Path(work) / "snapshot.sqlite3")) as snapshot:
            capture_sqlite(source, snapshot)
            media_count = verify_assets(snapshot, media_dir, agent_key)
            with psycopg.connect(dsn, connect_timeout=5) as db:
                result = import_rows(snapshot, db)
                if not apply or result["already_imported"]:
                    db.rollback()
    return {"applied": apply, "verified_media": media_count, **result}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_mutually_exclusive_group(required=True)
    actions.add_argument("--init", action="store_true", help="Create the schema without loading SQLite data")
    actions.add_argument("--sqlite", type=Path, help="Original SQLite database or complete SQLite snapshot")
    parser.add_argument("--media-dir", type=Path, help="Directory containing content-addressed media")
    parser.add_argument("--agent-key-file", type=Path, help="Original Fernet key for saved provider settings")
    parser.add_argument("--apply", action="store_true", help="Commit the import into the PostgreSQL database")
    parser.add_argument("--bootstrap-admin", action="store_true",
                        help="Provision the configured CAMPUS_ADMIN account during --init")
    args = parser.parse_args()
    if args.bootstrap_admin and not args.init:
        parser.error("--bootstrap-admin requires --init")

    dsn = os.getenv("CAMPUS_DATABASE_URL")
    if not dsn:
        parser.error("Set CAMPUS_DATABASE_URL for the target database")
    try:
        if args.init:
            with psycopg.connect(dsn, connect_timeout=5) as db:
                db.execute("SET LOCAL lock_timeout='10s'")
                db.execute("SELECT pg_advisory_xact_lock(%s)", (WRITE_LOCK,))
                initialize(db)
            if args.bootstrap_admin:
                with closing(PostgresConnection(dsn)) as db, db:
                    db.execute("BEGIN IMMEDIATE")
                    ensure_admin(db)
            print("PostgreSQL schema initialized")
        else:
            result = migrate_sqlite(
                args.sqlite, args.media_dir or args.sqlite.parent / "media",
                args.agent_key_file or args.sqlite.parent / "agent-key.fernet", dsn, apply=args.apply,
            )
            print(json.dumps(result))
    except psycopg.Error as error:
        parser.exit(1, f"PostgreSQL rejected the operation (SQLSTATE {error.sqlstate or 'connection error'}"
                       f", constraint {error.diag.constraint_name or 'none'}).\n")
    except (ValueError, OSError, sqlite3.Error) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
