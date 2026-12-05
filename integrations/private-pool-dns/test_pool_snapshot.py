import json
from hashlib import sha256
from pathlib import Path
import sys
import tempfile
import unittest

from pool_snapshot import LocalPoolReader, PoolReports, Scope, encode


class PoolSnapshotTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.scope = Scope.read("12345678-1234-4123-8123-123456789abc;38;pool.example.com")
        self.receiver = PoolReports(self.root / "receiver.db", self.scope)

    def snapshot(self, revision, addresses):
        return {"kind": "pool", "pool_id": self.scope.pool_id, "tunnel_id": self.scope.tunnel_id,
                "alias": self.scope.alias, "revision": revision, "addresses": addresses,
                "sha256": sha256(encode(addresses)).hexdigest()}

    def test_whole_set_is_idempotent_and_survives_restarts(self):
        first = self.snapshot(1, ["1.1.1.1", "8.8.8.8"])
        second = self.snapshot(2, ["8.8.4.4", "8.8.8.8"])
        self.assertEqual(self.receiver.record(first)[1]["status"], "updated")
        self.assertEqual(self.receiver.record(first)[1]["status"], "duplicate")
        readers = [self.root / name for name in ("mainland.json", "hongkong.json")]
        for reader in readers:
            self.assertTrue(LocalPoolReader(self.scope, reader).refresh(self.receiver.snapshot()))
        self.assertEqual(self.receiver.record(second)[0], 200)
        self.assertEqual(self.receiver.record(first)[0], 409)
        self.assertEqual(self.receiver.record(self.snapshot(2, ["1.0.0.1"]))[0], 409)
        receiver = PoolReports(self.root / "receiver.db", self.scope)
        for reader in readers:
            local = LocalPoolReader(self.scope, reader)
            self.assertTrue(local.refresh(receiver.snapshot()))
            self.assertFalse(local.refresh(first))
            self.assertFalse(local.refresh(None))
            self.assertEqual(second, json.loads(reader.read_bytes()))
            self.assertEqual(local.current, LocalPoolReader(self.scope, reader).current)

    def test_rejected_observations_leave_last_good_set_alone(self):
        good = self.snapshot(1, ["1.1.1.1"])
        self.assertEqual(self.receiver.record(good)[0], 200)
        for payload in (self.snapshot(2, []), self.snapshot(2, ["192.168.1.2"]),
                        self.snapshot(2, ["8.8.8.8", "8.8.8.8"]), dict(good, sha256="bad")):
            self.assertEqual(self.receiver.record(payload)[0], 422)
        self.assertEqual(self.receiver.record(dict(good, alias="other.example.com"))[0], 403)
        self.assertEqual(self.receiver.snapshot(), good)

    def test_both_readers_answer_the_same_revision_and_ttl(self):
        wheel = Path(__file__).resolve().parents[1] / "xboard-node-address-sync" / "NodeAddressSync" / "dns" / "dnspython-2.8.0-py3-none-any.whl"
        sys.path.insert(0, str(wheel))
        self.addCleanup(sys.path.remove, str(wheel))
        import dns.message

        snapshot = self.snapshot(7, ["1.1.1.1", "8.8.8.8"])
        query = dns.message.make_query(self.scope.alias, "A")
        states = []
        for region in ("mainland", "hongkong"):
            reader = LocalPoolReader(self.scope, self.root / f"{region}.json")
            self.assertIsNone(reader.answer(query))
            self.assertTrue(reader.refresh(snapshot))
            reply = reader.answer(query)
            self.assertTrue(query.is_response(reply))
            self.assertEqual(reply.answer[0].ttl, 30)
            self.assertEqual({record.address for record in reply.answer[0]}, set(snapshot["addresses"]))
            self.assertFalse(reader.answer(dns.message.make_query(self.scope.alias, "AAAA")).answer)
            states.append(reader.current)
        self.assertEqual(states[0], states[1])


if __name__ == "__main__":
    unittest.main()
