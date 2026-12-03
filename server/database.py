"""Connection and transaction compatibility for the SQLite to PostgreSQL transition."""

import os
import sqlite3
import time


WRITE_LOCK = 1610613545
_WRITES = {"INSERT", "UPDATE", "DELETE"}


class DataIntegrityError(Exception):
    pass


INTEGRITY_ERRORS = (sqlite3.IntegrityError, DataIntegrityError)


class Record:
    """Use positional and named columns as callers do with sqlite3.Row."""

    def __init__(self, positions, values):
        self._positions = positions
        self._values = values

    def __getitem__(self, key):
        return self._values[self._positions[key.lower()] if isinstance(key, str) else key]

    def __iter__(self):
        return iter(self._values)

    def keys(self):
        return self._positions.keys()


def _record_factory(cursor):
    positions = {}
    for index, column in enumerate(cursor.description or ()):
        positions.setdefault(column.name.lower(), index)
    return lambda values: Record(positions, values)


class PostgresConnection:
    def __init__(self, dsn):
        import psycopg

        self._driver = psycopg
        self._connection = psycopg.connect(
            dsn, autocommit=True, connect_timeout=5, cursor_factory=psycopg.ClientCursor,
            row_factory=_record_factory,
        )
        self._connection.execute("SET lock_timeout='10s'; SET statement_timeout='15s'")
        info = self._connection.info
        self.cache_identity = (info.host, info.port, info.dbname, info.user,
                               self._connection.execute("SELECT current_schema()").fetchone()[0])

    def _begin_write(self):
        self._connection.execute("BEGIN")
        self._connection.execute("SELECT pg_advisory_xact_lock(%s)", (WRITE_LOCK,))

    def execute(self, sql, params=()):
        command = sql.strip().upper()
        if command == "BEGIN IMMEDIATE":
            self._begin_write()
            return
        if command == "BEGIN":
            self._connection.execute("BEGIN ISOLATION LEVEL REPEATABLE READ")
            return
        if command.split(None, 1)[0] in _WRITES and self._idle():
            self._begin_write()
        try:
            return self._connection.execute(sql.replace("?", "%s"), params)
        except self._driver.IntegrityError as error:
            raise DataIntegrityError(error.diag.constraint_name) from None

    def executemany(self, sql, rows):
        if self._idle():
            self._begin_write()
        cursor = self._connection.cursor()
        try:
            return cursor.executemany(sql.replace("?", "%s"), rows)
        except self._driver.IntegrityError as error:
            raise DataIntegrityError(error.diag.constraint_name) from None

    def _idle(self):
        return self._connection.info.transaction_status == self._driver.pq.TransactionStatus.IDLE

    def commit(self):
        self._connection.commit()

    def rollback(self):
        self._connection.rollback()

    def close(self):
        self._connection.close()

    def __enter__(self):
        return self

    def __exit__(self, error_type, *_):
        if error_type is None:
            self.commit()
        else:
            self.rollback()


def open_database(path, dsn=None):
    dsn = os.getenv("CAMPUS_DATABASE_URL") if dsn is None else dsn
    if dsn:
        return PostgresConnection(dsn)
    db = sqlite3.connect(path, timeout=10)
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA foreign_keys=ON")
    return db


def reference_revision(db):
    row = db.execute("SELECT revision FROM campus_reference_state WHERE singleton").fetchone()
    if row is None:
        raise RuntimeError("PostgreSQL schema requires initialization")
    return row[0]


def clock_seconds(db):
    if isinstance(db, PostgresConnection):
        return db.execute("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint").fetchone()[0]
    return int(time.time())


def campus_day_expression(db, column):
    return f"campus_day({column})" if isinstance(db, PostgresConnection) else f"date({column},'+8 hours')"
