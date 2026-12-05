"""Persist and serve whole IPv4 sets received over the existing relay reporting channel."""

from contextlib import closing
from dataclasses import dataclass
from hashlib import sha256
import ipaddress
import json
import os
from pathlib import Path
import re
import sqlite3
import tempfile


TTL = 30
POOL_STATE_FIELD = "pool_snapshot"


@dataclass(frozen=True)
class Scope:
    pool_id: str
    tunnel_id: int
    alias: str

    @classmethod
    def read(cls, value):
        if not value:
            return None
        pool_id, tunnel_id, alias = value.split(";")
        if not re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", pool_id):
            raise ValueError("Invalid pool ID")
        if not re.fullmatch(r"[1-9][0-9]{0,17}", tunnel_id):
            raise ValueError("Invalid tunnel ID")
        if len(alias) > 253 or not re.fullmatch(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", alias):
            raise ValueError("Invalid alias")
        return cls(pool_id, int(tunnel_id), alias)

    def matches(self, data):
        return (self.pool_id == data.get("pool_id") and type(data.get("tunnel_id")) is int
                and self.tunnel_id == data["tunnel_id"] and self.alias == data.get("alias"))


@dataclass(frozen=True)
class Snapshot:
    revision: int
    digest: str
    addresses: tuple[str, ...]

    @classmethod
    def read(cls, data, scope):
        if not isinstance(data, dict) or not scope.matches(data) or data.get("kind") != "pool":
            raise ValueError("Invalid pool identity")
        revision, digest, supplied = data.get("revision"), data.get("sha256"), data.get("addresses")
        if type(revision) is not int or not 0 < revision <= 2**63 - 1:
            raise ValueError("Invalid revision")
        if not isinstance(supplied, list) or not 1 <= len(supplied) <= 64:
            raise ValueError("Invalid address set")
        for value in supplied:
            if not isinstance(value, str):
                raise ValueError("Invalid address")
            address = ipaddress.IPv4Address(value)
            if not address.is_global or address.is_multicast or address.is_reserved:
                raise ValueError("Invalid address")
        if supplied != sorted(set(supplied)) or digest != sha256(encode(supplied)).hexdigest():
            raise ValueError("Invalid record digest or ordering")
        return cls(revision, digest, tuple(supplied))

    def data(self, scope):
        return {"kind": "pool", "pool_id": scope.pool_id, "tunnel_id": scope.tunnel_id, "alias": scope.alias,
                "revision": self.revision, "sha256": self.digest, "addresses": list(self.addresses)}


def encode(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=True).encode("ascii")


class PoolReports:
    def __init__(self, database, scope):
        self.scope = scope
        self.database = database
        if self.scope:
            with closing(self.connect()) as conn, conn:
                conn.execute("CREATE TABLE IF NOT EXISTS pool_snapshot (scope TEXT PRIMARY KEY, value BLOB NOT NULL)")

    def connect(self):
        return sqlite3.connect(self.database, timeout=3)

    def scope_key(self):
        return f"{self.scope.pool_id};{self.scope.tunnel_id};{self.scope.alias}"

    def previous(self, conn):
        row = conn.execute("SELECT value FROM pool_snapshot WHERE scope=?", (self.scope_key(),)).fetchone()
        return Snapshot.read(json.loads(row[0]), self.scope) if row else None

    def record(self, data):
        if not self.scope or not self.scope.matches(data):
            return 403, {"error": "unknown pool binding"}
        try:
            value = Snapshot.read(data, self.scope)
        except ValueError:
            return 422, {"error": "invalid pool snapshot"}
        with closing(self.connect()) as conn, conn:
            conn.execute("BEGIN IMMEDIATE")
            previous = self.previous(conn)
            if previous and value.revision <= previous.revision:
                if previous != value:
                    return 409, {"error": "stale or conflicting pool revision"}
                status = "duplicate"
            else:
                conn.execute("INSERT OR REPLACE INTO pool_snapshot VALUES(?,?)",
                             (self.scope_key(), encode(value.data(self.scope))))
                status = "updated"
        return 200, {**value.data(self.scope), "status": status}

    def snapshot(self):
        if not self.scope:
            return None
        with closing(self.connect()) as conn:
            value = self.previous(conn)
        return value.data(self.scope) if value else None


class LocalPoolReader:
    def __init__(self, scope, path):
        self.scope = scope
        self.path = path
        self.current = None
        if scope:
            try:
                self.current = Snapshot.read(json.loads(path.read_bytes()), scope)
            except (FileNotFoundError, ValueError):
                pass

    @classmethod
    def from_environment(cls):
        scope = Scope.read(os.environ.get("NV_DNS_POOL_SCOPE", ""))
        return cls(scope, Path(os.environ["STATE_DIRECTORY"]) / "pool-snapshot.json" if scope else None)

    def refresh(self, data):
        if not self.scope or data is None:
            return False
        try:
            snapshot = Snapshot.read(data, self.scope)
            if self.current and snapshot.revision <= self.current.revision:
                return snapshot == self.current
            self.save(encode(snapshot.data(self.scope)))
        except (ValueError, OSError):
            return False
        self.current = snapshot
        return True

    def save(self, content):
        temporary = None
        try:
            with tempfile.NamedTemporaryFile(dir=self.path.parent, delete=False) as stream:
                temporary = Path(stream.name)
                stream.write(content)
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(temporary, self.path)
            if os.name == "posix":
                fd = os.open(self.path.parent, os.O_DIRECTORY)
                try:
                    os.fsync(fd)
                finally:
                    os.close(fd)
        finally:
            if temporary:
                temporary.unlink(missing_ok=True)

    def answer(self, query):
        if not self.current:
            return None
        import dns.flags
        import dns.message
        import dns.rdataclass
        import dns.rdatatype
        import dns.rrset

        question = query.question[0]
        if (question.rdclass != dns.rdataclass.IN or question.rdtype not in (dns.rdatatype.A, dns.rdatatype.AAAA)
                or question.name.to_text(omit_final_dot=True).lower() != self.scope.alias):
            return None
        reply = dns.message.make_response(query)
        reply.flags |= dns.flags.AA
        if question.rdtype == dns.rdatatype.A:
            reply.answer.append(dns.rrset.from_text(question.name, TTL, "IN", "A", *self.current.addresses))
        return reply
