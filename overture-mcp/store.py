"""Where the HTTP mode keeps logins, so that restarting the server does not end them.

Two kinds of secret, kept in two ways:

- Our own tokens are only compared, so only their SHA-256 is stored. Whoever reads
  the file cannot use them.
- The Overture tokens behind them are sent to Overture again, so they cannot be
  hashed. They are encrypted, with a key kept in a file of its own.

The key sits on the same disk, so this helps when the database alone gets out, in a
backup for example, not against someone who can read all of this user's files.
"""

import hashlib
import json
import os
import sqlite3
import time
from pathlib import Path
from typing import Any

from cryptography.fernet import Fernet, InvalidToken

SCHEMA = """
CREATE TABLE IF NOT EXISTS apps (
    client_id TEXT PRIMARY KEY,
    sealed    BLOB NOT NULL
);
CREATE TABLE IF NOT EXISTS tokens (
    hash       TEXT PRIMARY KEY,  -- SHA-256 of our token, never the token itself
    kind       TEXT NOT NULL CHECK (kind IN ('access', 'refresh')),
    expires_at REAL NOT NULL,
    sealed     BLOB NOT NULL      -- the rest, Overture's tokens included, encrypted
);
"""


def hashed(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def private_file(path: Path) -> None:
    """Creates the file if needed, readable and writable by this user only."""
    os.close(os.open(path, os.O_CREAT | os.O_WRONLY, 0o600))
    os.chmod(path, 0o600)


class LoginStore:
    def __init__(self, database: str | Path, key: bytes) -> None:
        self.fernet = Fernet(key)  # ValueError if this is not a key
        self.db = sqlite3.connect(database)
        self.db.executescript(SCHEMA)

    @classmethod
    def in_memory(cls) -> "LoginStore":
        """For stdio and the tests, which never log in over OAuth: nothing on disk."""
        return cls(":memory:", Fernet.generate_key())

    @classmethod
    def on_disk(cls, database: Path) -> "LoginStore":
        key_file = database.with_suffix(".key")
        if not key_file.exists():
            # A new key cannot read what an old one sealed, so the logins in the
            # database, if any, are then as good as gone: everyone logs in again.
            private_file(key_file)
            key_file.write_bytes(Fernet.generate_key())
        private_file(database)
        try:
            return cls(database, key_file.read_bytes())
        except ValueError as error:
            raise SystemExit(
                f"{key_file} does not hold a key. Delete it and {database.name}, "
                "and everyone logs in again."
            ) from error

    def seal(self, data: dict[str, Any]) -> bytes:
        return self.fernet.encrypt(json.dumps(data).encode())

    def unseal(self, sealed: bytes) -> dict[str, Any] | None:
        try:
            return json.loads(self.fernet.decrypt(sealed))
        except InvalidToken:
            return None  # sealed with another key: as if it had never been stored

    def put_app(self, client_id: str, data: dict[str, Any]) -> None:
        with self.db:
            self.db.execute(
                "INSERT OR REPLACE INTO apps VALUES (?, ?)", (client_id, self.seal(data))
            )

    def app(self, client_id: str) -> dict[str, Any] | None:
        row = self.db.execute(
            "SELECT sealed FROM apps WHERE client_id = ?", (client_id,)
        ).fetchone()
        return None if row is None else self.unseal(row[0])

    def save(
        self,
        tokens: list[tuple[str, str, float, dict[str, Any]]],
        replacing: str | None = None,
    ) -> None:
        """Stores (kind, token, expires_at, data) rows, and drops `replacing`, at once.

        Overture accepts each of its refresh tokens once. So after a renewal the new
        one has to be on disk before the app hears of it, and the old one goes with it.
        """
        with self.db:
            if replacing is not None:
                self.db.execute("DELETE FROM tokens WHERE hash = ?", (hashed(replacing),))
            self.db.executemany(
                "INSERT INTO tokens VALUES (?, ?, ?, ?)",
                [
                    (hashed(token), kind, expires_at, self.seal(data))
                    for kind, token, expires_at, data in tokens
                ],
            )

    def token(self, kind: str, token: str) -> dict[str, Any] | None:
        row = self.db.execute(
            "SELECT sealed FROM tokens WHERE hash = ? AND kind = ?", (hashed(token), kind)
        ).fetchone()
        if row is None:
            return None
        data = self.unseal(row[0])
        if data is None:
            self.drop(token)
        return data

    def drop(self, token: str) -> None:
        with self.db:
            self.db.execute("DELETE FROM tokens WHERE hash = ?", (hashed(token),))

    def close(self) -> None:
        self.db.close()

    def forget_expired(self, now: float | None = None) -> None:
        with self.db:
            self.db.execute(
                "DELETE FROM tokens WHERE expires_at < ?",
                (time.time() if now is None else now,),
            )
