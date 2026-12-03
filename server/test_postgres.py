"""Compatibility and concurrency tests against an actual PostgreSQL server."""

import os
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from threading import Barrier
from unittest.mock import patch
from uuid import uuid4

import test_api
from app import App
from catalog import connect
from database import WRITE_LOCK


TEST_DSN = os.getenv("CAMPUS_TEST_DATABASE_URL")


@unittest.skipUnless(TEST_DSN, "Set CAMPUS_TEST_DATABASE_URL to exercise PostgreSQL")
class PostgresFlow(unittest.TestCase):
    call = test_api.CatalogFlow.call
    register = test_api.CatalogFlow.register
    photo = test_api.CatalogFlow.photo
    submit = test_api.CatalogFlow.submit

    def setUp(self):
        import psycopg
        from psycopg import sql
        from psycopg.conninfo import make_conninfo

        schema = "campus_test_" + uuid4().hex
        control = psycopg.connect(TEST_DSN, autocommit=True)
        self.addCleanup(control.close)
        control.execute(sql.SQL("CREATE SCHEMA {}").format(sql.Identifier(schema)))
        self.addCleanup(control.execute, sql.SQL("DROP SCHEMA {} CASCADE").format(sql.Identifier(schema)))
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.data = Path(folder.name)
        self.dsn = make_conninfo(TEST_DSN, options=f"-c search_path={schema}")
        self._patch = patch.dict(os.environ, {
            "CAMPUS_DATABASE_URL": self.dsn, "CAMPUS_DISABLE_DEFAULT_ADMIN": "1",
        })
        self._patch.start()
        self.addCleanup(self._patch.stop)

    def start_app(self, *, initialize_schema=True):
        import psycopg
        from migrate_postgres import initialize

        if initialize_schema:
            with psycopg.connect(self.dsn) as db:
                initialize(db)
        self.app = App(self.data, None)
        self.member = self.register("member@example.edu")
        self.reviewer = self.register("review@example.edu")
        with closing(connect(self.app.db_path)) as db, db:
            db.execute("UPDATE users SET role='reviewer' WHERE email='review@example.edu'")

    def test_public_and_private_http_contract(self):
        self.start_app()
        test_api.CatalogFlow.test_journal_lists_confirmed_sightings_and_keeps_favorites_private(self)
        test_api.CatalogFlow.test_sessions_recover_and_validation(self)

    def test_joint_identity_http_contract(self):
        self.start_app()
        test_api.CatalogFlow.test_joint_discovery_names_and_tied_poll_notifies_only_author(self)

    def test_poll_and_deadline_contract(self):
        self.start_app()
        test_api.CatalogFlow.test_community_voting_cutoff_and_first_public_name(self)

    def test_vote_waiting_for_topic_lock_cannot_cross_deadline(self):
        import psycopg
        from community import close_due

        self.start_app()
        upload = self.call("/api/sightings", dict(self.submit(self.photo(), "deadline"), cloud_photo=False),
                           self.member)[0]
        sid = upload["sightings"][0]["id"]
        path = f"/api/community/{sid}/vote"
        self.call(path, {"choice": "new"}, self.member)

        def settle():
            with closing(connect(self.app.db_path)) as db:
                close_due(db)

        with psycopg.connect(self.dsn, autocommit=True) as control, ThreadPoolExecutor(2) as pool:
            deadline = control.execute("""
                UPDATE community_topics SET closes=floor(extract(epoch FROM clock_timestamp()))::bigint+4
                WHERE sighting_id=%s RETURNING closes
            """, (sid,)).fetchone()[0]
            with control.transaction():
                control.execute("SELECT 1 FROM community_topics WHERE sighting_id=%s FOR UPDATE", (sid,))
                late = pool.submit(self.call, path, {"choice": "unclear"}, self.reviewer, 409)
                while True:
                    control.execute("SELECT pg_stat_clear_snapshot()")
                    waiting, now = control.execute("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity WHERE datname=current_database()
                            AND wait_event_type='Lock'
                            AND query LIKE 'SELECT * FROM community_topics WHERE sighting_id=%FOR UPDATE'
                        ), extract(epoch FROM clock_timestamp())
                    """).fetchone()
                    self.assertLess(now, deadline, "vote did not request the topic lock before the deadline")
                    if waiting:
                        break
                    time.sleep(.02)
                control.execute("SELECT pg_sleep(%s)", (float(deadline - now) + .05,))
                settlement = pool.submit(settle)
            late.result(timeout=10)
            settlement.result(timeout=10)

        topic = self.call("/api/community", cookie=self.member)[0]["topics"][0]
        self.assertEqual((topic["result"], topic["state"]), ("new", "public_name"))
        self.assertEqual(sum(o["votes"] for o in topic["options"]), 1)

    def test_concurrent_upload_vote_review_and_name(self):
        import psycopg

        self.start_app()

        def parallel(operation, workers=32):
            barrier = Barrier(workers)

            def run(index):
                barrier.wait(timeout=10)
                return operation(index)

            with ThreadPoolExecutor(workers) as pool:
                return list(pool.map(run, range(workers)))

        payload = dict(self.submit(self.photo(), "pg-concurrent"), cloud_photo=False)
        submissions = parallel(lambda _: self.call("/api/sightings", payload, self.member)[0])
        ids = {item["sightings"][0]["id"] for item in submissions}
        self.assertEqual(len(ids), 1)
        sid = ids.pop()
        with psycopg.connect(self.dsn) as raw:
            self.assertEqual(raw.execute("SELECT count(*) FROM frames").fetchone()[0], 1)
            self.assertEqual(raw.execute("SELECT count(*) FROM sightings").fetchone()[0], 1)
        votes = parallel(lambda _: self.call(
            f"/api/community/{sid}/vote", {"choice": "new"}, self.member, (200, 409)
        )[0])
        self.assertEqual(sum(item.get("ok", False) for item in votes), 1)

        # A direct write still has to choose one of the options for this topic.
        with self.assertRaises(psycopg.errors.ForeignKeyViolation), psycopg.connect(self.dsn) as raw:
            raw.execute("INSERT INTO community_votes(sighting_id,user_id,choice) VALUES(%s,2,'other')", (sid,))

        with psycopg.connect(self.dsn) as raw:
            raw.execute("SELECT pg_advisory_xact_lock(%s)", (WRITE_LOCK,))
            raw.execute("UPDATE community_topics SET closes=0 WHERE sighting_id=%s", (sid,))
        settled = parallel(lambda _: self.call(f"/api/community/{sid}/vote", {"choice": "new"},
                                                self.reviewer, 409)[0])
        self.assertEqual(len(settled), 32)
        with self.assertRaises(psycopg.errors.CheckViolation), psycopg.connect(self.dsn) as raw:
            raw.execute("INSERT INTO community_votes(sighting_id,user_id,choice) VALUES(%s,2,'new')", (sid,))

        names = parallel(lambda index: self.call(
            f"/api/community/{sid}/name", {"name": f"琴园{index}"}, self.reviewer, (200, 409)
        )[0])
        self.assertEqual(sum("name" in item for item in names), 1)
        with psycopg.connect(self.dsn) as raw:
            self.assertEqual(raw.execute("SELECT count(*) FROM cats").fetchone()[0], 1)
            self.assertEqual(raw.execute("SELECT count(*) FROM community_votes").fetchone()[0], 1)

        pending = self.call("/api/sightings", self.submit(self.photo(1), "pg-review"), self.member)[0]
        pending_id = pending["sightings"][0]["id"]
        reviews = parallel(lambda _: self.call(
            f"/api/review/{pending_id}", {"action": "reject", "reason": "确认无可用资料"},
            self.reviewer, (200, 409)
        )[0])
        self.assertEqual(sum(item.get("status") == "rejected" for item in reviews), 1)

    def test_import_replay_and_failure_recovery(self):
        import psycopg
        from cryptography.fernet import Fernet
        from migrate_postgres import migrate_sqlite

        original = self.data / "old"
        with patch.dict(os.environ, {"CAMPUS_DATABASE_URL": ""}):
            self.app = App(original, None)
            self.member = self.register("old@example.edu")
            self.reviewer = self.register("other@example.edu")
            old_photo = self.app.media
            payload = dict(self.submit(self.photo(), "old-request"), cloud_photo=False)
            old_reply = self.call("/api/sightings", payload, self.member)[0]
            sid = old_reply["sightings"][0]["id"]
            self.call(f"/api/community/{sid}/vote", {"choice": "new"}, self.member)
            with closing(connect(self.app.db_path)) as db, db:
                db.execute("UPDATE community_topics SET closes=0 WHERE sighting_id=?", (sid,))
                db.execute("UPDATE sqlite_sequence SET seq=20 WHERE name='sightings'")
                key = Fernet.generate_key()
                key_file = original / "agent-key.fernet"
                key_file.write_bytes(key)
                db.execute("INSERT INTO agent_providers VALUES(0,?,?,?,?,?)",
                           ("https://example.com/v1", "model", "", "chat", Fernet(key).encrypt(b"candidate")))
            self.call("/api/community", cookie=self.member)
            # Old SQLite allowed direct insertion of an unknown option. The new FK aborts the entire import.
            with closing(connect(self.app.db_path)) as db, db:
                db.execute("UPDATE community_votes SET choice='unknown' WHERE sighting_id=?", (sid,))

        args = (self.app.db_path, old_photo, key_file, self.dsn)
        with self.assertRaises(psycopg.errors.ForeignKeyViolation):
            migrate_sqlite(*args, apply=True)
        with psycopg.connect(self.dsn) as raw:
            self.assertIsNone(raw.execute("SELECT to_regclass('users')").fetchone()[0])
        with patch.dict(os.environ, {"CAMPUS_DATABASE_URL": ""}):
            with closing(connect(self.app.db_path)) as db, db:
                db.execute("UPDATE community_votes SET choice='new' WHERE sighting_id=?", (sid,))
        dry_run = migrate_sqlite(*args)
        self.assertEqual(dry_run["tables"]["users"], 2)
        self.assertFalse(dry_run["applied"])
        with psycopg.connect(self.dsn) as raw:
            self.assertIsNone(raw.execute("SELECT to_regclass('users')").fetchone()[0])
        result = migrate_sqlite(*args, apply=True)
        self.assertTrue(result["applied"])
        self.assertEqual(result["tables"]["community_votes"], 1)
        self.assertTrue(migrate_sqlite(*args, apply=True)["already_imported"])

        self.app = App(original, None)
        self.assertIsNotNone(self.call("/api/session", cookie=self.member)[0]["user"])
        self.call(f"/media/crop/{sid}.jpg", cookie=self.member)
        self.assertEqual(self.call("/api/sightings", payload, self.member)[0]["sightings"][0]["id"], sid)
        topic = self.call("/api/community", cookie=self.member)[0]["topics"][0]
        self.assertEqual((topic["id"], topic["result"], topic["state"]), (sid, "new", "public_name"))
        next_shot = self.call("/api/sightings", self.submit(self.photo(1), "new-request"), self.member)[0]
        self.assertEqual(next_shot["sightings"][0]["id"], 21)
