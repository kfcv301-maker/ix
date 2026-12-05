"""Apply the pool extension to an existing private DNS source tree in a staging directory."""

from pathlib import Path
import shutil
import sys


def insert(text, original, replacement):
    if text.count(original) != 1:
        raise ValueError(f"Unrecognized private DNS source near {original.splitlines()[0]!r}")
    return text.replace(original, replacement)


def reports(source):
    if "from pool_snapshot import" in source:
        return source
    source = insert(source, "import dns.flags\n", "import dns.flags\nfrom pool_snapshot import LocalPoolReader, PoolReports, Scope, POOL_STATE_FIELD\n")
    source = insert(source, '        self.database = database\n',
                    '        self.database = database\n        self.pools = PoolReports(database, Scope.read(config.get("pool_scope", "")))\n')
    source = insert(source, '    def record(self, data):\n',
                    '    def record(self, data):\n        if data.get("kind") == "pool":\n'
                    '            status, result = self.pools.record(data)\n'
                    '            return status, ({**self.connection, **result} if status == 200 else result)\n')
    source = insert(source, '                state = self.server.reports.snapshot()\n',
                    '                state = self.server.reports.snapshot()\n'
                    '                pool = self.server.reports.pools.snapshot()\n'
                    '                if pool is not None:\n                    state[POOL_STATE_FIELD] = pool\n')
    source = insert(source, '        self.records = {}\n',
                    '        self.records = {}\n        self.pool_reader = LocalPoolReader.from_environment()\n')
    source = insert(source, '        self.records = records\n',
                    '        self.pool_reader.refresh(content.get(POOL_STATE_FIELD))\n        self.records = records\n')
    return source


def resolver(source):
    if "self.reports.pool_reader.answer(query)" in source:
        return source
    position = source.index("class SplitResolver:")
    prefix, content = source[:position], source[position:]
    content = insert(content, '    def answer(self, query):\n        question = query.question[0]\n',
                     '    def answer(self, query):\n        if self.reports:\n'
                     '            pooled = self.reports.pool_reader.answer(query)\n'
                     '            if pooled is not None:\n                return pooled\n'
                     '        question = query.question[0]\n')
    return prefix + content


def stage(source, destination):
    files = {"relay_reporting.py": reports, "production_dns.py": resolver}
    parsed = {}
    for filename, transform in files.items():
        path = source / filename
        if path.is_file():
            code = transform(path.read_text(encoding="utf-8"))
            compile(code, filename, "exec")
            parsed[filename] = code
    if not parsed:
        raise ValueError("No private DNS source files found")
    destination.mkdir(exist_ok=True)
    for filename, code in parsed.items():
        (destination / filename).write_text(code, encoding="utf-8", newline="\n")
    shutil.copyfile(Path(__file__).with_name("pool_snapshot.py"), destination / "pool_snapshot.py")


if __name__ == "__main__":
    stage(Path(sys.argv[1]), Path(sys.argv[2]))
