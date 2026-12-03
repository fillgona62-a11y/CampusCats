import hashlib
import os
import shutil
import unittest
import uuid
from contextlib import contextmanager
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

import psycopg
from cryptography.fernet import Fernet
from psycopg import sql
from psycopg.conninfo import make_conninfo

from backup_postgres import restore_backup, write_backup
from migrate_postgres import initialize


TEST_DSN = os.getenv("CAMPUS_TEST_DATABASE_URL")


@unittest.skipUnless(TEST_DSN and shutil.which("pg_dump") and shutil.which("pg_restore"),
                     "requires disposable PostgreSQL and its client tools")
class BackupPostgresTests(unittest.TestCase):
    @contextmanager
    def database(self):
        name = "campuscats_backup_" + uuid.uuid4().hex
        with psycopg.connect(TEST_DSN, autocommit=True) as admin:
            admin.execute(sql.SQL("CREATE DATABASE {}").format(sql.Identifier(name)))
            try:
                yield make_conninfo(TEST_DSN, dbname=name)
            finally:
                admin.execute(sql.SQL("DROP DATABASE {}").format(sql.Identifier(name)))

    def test_restores_database_media_and_encrypted_agent_settings(self):
        with TemporaryDirectory() as scratch, self.database() as source, self.database() as destination:
            folder = Path(scratch)
            old_data, new_data = folder / "source", folder / "target"
            old_data.mkdir()
            new_data.mkdir()
            old_media = old_data / "media"
            old_media.mkdir()
            key = Fernet.generate_key()
            agent_key = old_data / "agent-key.fernet"
            agent_key.write_bytes(key)
            payload = b"fixture content-addressed photo"
            filename = hashlib.sha256(payload).hexdigest() + ".jpg"
            (old_media / filename).write_bytes(payload)
            with psycopg.connect(source) as db:
                initialize(db)
                db.execute("""INSERT INTO users(id,email,nickname,salt,password_hash,recovery_hash)
                              VALUES(42,'cat@example.test','cat','salt','password','recovery')""")
                db.execute("""INSERT INTO frames(user_id,request_id,request_hash,image,area,note,observed_at)
                              VALUES(42,'req','digest',%s,'campus','note','2026-12-03')""", (filename,))
                db.execute("""INSERT INTO agent_providers(owner,base_url,chat_model,vision_model,protocol,secret)
                              VALUES(42,'https://fixture.test','chat','','openai',%s)""",
                           (Fernet(key).encrypt(b"fixture"),))

            archive = folder / "backup.zip"
            self.assertEqual(write_backup(source, old_data, old_media, archive), 1)
            with ZipFile(archive) as zipped:
                self.assertNotIn("agent-key.fernet", zipped.namelist())
            new_media = new_data / "media"
            with self.assertRaisesRegex(ValueError, "original Agent encryption key"):
                restore_backup(destination, new_data, new_media, archive)
            self.assertFalse(new_media.exists())

            (new_data / "agent-key.fernet").write_bytes(key)
            self.assertEqual(restore_backup(destination, new_data, new_media, archive), 1)
            self.assertEqual((new_media / filename).read_bytes(), payload)
            with psycopg.connect(destination) as db:
                self.assertEqual(db.execute("SELECT user_id,image FROM frames").fetchall(), [(42, filename)])
                encrypted = db.execute("SELECT secret FROM agent_providers WHERE owner=42").fetchone()[0]
                self.assertEqual(Fernet(key).decrypt(encrypted), b"fixture")
            with self.assertRaisesRegex(ValueError, "new PostgreSQL database"):
                restore_backup(destination, new_data, folder / "empty", archive)
