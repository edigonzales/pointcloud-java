"""Generate oversized COPC chunks with PDAL and exercise the JVM's serial HTTP fallback."""

import argparse
from filecmp import cmp
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import random
import re
import struct
import subprocess
import tempfile
from threading import Thread


MAX_RANGE = 8 << 20
POINTS = 30_000
EXTRA_FIELDS = 96
RECORD_LENGTH = 30 + EXTRA_FIELDS * 8


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(command, env=None):
    result = subprocess.run(command, env=env, text=True, capture_output=True, timeout=120)
    require(result.returncode == 0, f"{result.args}\n{result.stdout}\n{result.stderr}")
    return result


def generate_fixture(pdal, work):
    source = work / "entropy.las"
    target = work / "entropy.copc.laz"
    payload = bytearray(EXTRA_FIELDS * 192)
    for dimension in range(EXTRA_FIELDS):
        start = dimension * 192
        payload[start + 2] = 7  # Unsigned 64-bit Extra Bytes.
        name = f"Entropy{dimension:03d}".encode("ascii")
        payload[start + 4:start + 4 + len(name)] = name
    vlr = struct.pack("<H16sHH32s", 0, b"LASF_Spec", 4, len(payload), b"") + payload
    header = bytearray(375)
    header[:4] = b"LASF"
    struct.pack_into("<H", header, 6, 17)
    header[24:26] = bytes((1, 4))
    struct.pack_into("<HIIBH", header, 94, len(header), len(header) + len(vlr), 1, 6, RECORD_LENGTH)
    struct.pack_into("<12d", header, 131, 0.01, 0.01, 0.01, 0, 0, 0, 100, 0, 1, 0, 1, 0)
    struct.pack_into("<QQ", header, 247, POINTS, POINTS)
    rng = random.Random(1204)
    with source.open("wb") as output:
        output.write(header + vlr)
        # Two corner points define the root extent. Most points land in one child.
        for point in range(POINTS):
            if point == 0:
                xyz = (0, 0, 0)
            elif point == 1:
                xyz = (10_000, 100, 100)
            else:
                xyz = (9000 + point % 50, 90 + point % 5, 98)
            output.write(struct.pack("<iiiHBBBBhHd", *xyz, 1, 0x11, 0, 1, 0, 0, 0, 0.0))
            output.write(rng.randbytes(EXTRA_FIELDS * 8))
    config = work / "generate.json"
    config.write_text(json.dumps([
        {"type": "readers.las", "filename": str(source)},
        {"type": "writers.copc", "filename": str(target), "threads": 1,
         "fixed_seed": True, "extra_dims": "all"},
    ]), encoding="utf-8")
    run([pdal, "pipeline", config])
    return target


def load_chunks(copc):
    chunks = []
    with copc.open("rb") as source:
        source.seek(375 + 54 + 40)
        pages = [struct.unpack("<QQ", source.read(16))]
        while pages:
            offset, size = pages.pop()
            source.seek(offset)
            for _, _, _, _, start, length, points in struct.iter_unpack("<4iQii", source.read(size)):
                if points == -1:
                    pages.append((start, length))
                elif points > 0:
                    chunks.append((start, length, points))
    return sorted(chunks)


def range_handler(copc, requests):
    size = copc.stat().st_size
    etag = '"large-copc-fixture"'

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_GET(self):
            selected = re.fullmatch(r"bytes=(\d+)-(\d+)", self.headers.get("Range", ""))
            if not selected:
                self.send_error(400, "Range required")
                return
            start, last = map(int, selected.groups())
            end = last + 1
            if end > size or not 0 < end - start <= MAX_RANGE:
                self.send_error(416, "Range exceeds object or response budget")
                return
            if (start, end) != (0, 589) and self.headers.get("If-Match") != etag:
                self.send_error(412, "Expected fixture validator")
                return
            requests.append((start, end))
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{last}/{size}")
            self.send_header("Content-Length", str(end - start))
            self.send_header("ETag", etag)
            self.end_headers()
            with copc.open("rb") as source:
                source.seek(start)
                while start < end:
                    body = source.read(min(64 << 10, end - start))
                    self.wfile.write(body)
                    start += len(body)

        def log_message(self, *_args):
            pass

    return Handler


def pipeline(cli, work, name, source, workers):
    las = work / f"{name}.las"
    metadata = work / f"{name}.json"
    config = work / f"{name}-pipeline.json"
    config.write_text(json.dumps([
        {"type": "readers.copc", "filename": str(source)},
        {"type": "writers.las", "filename": str(las), "forward": "all", "extra_dims": "all"},
    ]), encoding="utf-8")
    run([cli, "--diagnostics", "pipeline", config, "--metadata", metadata, "--laz-workers", str(workers)],
        env=dict(os.environ, JAVA_OPTS="-Xmx512m"))
    result = json.loads(metadata.read_text(encoding="utf-8"))
    require(result["pointsRead"] == result["pointsWritten"] == POINTS, "Unexpected output point count")
    return las, metadata


def check(pdal, cli, work):
    copc = generate_fixture(pdal, work)
    chunks = load_chunks(copc)
    largest = max(length for _, length, _ in chunks)
    require(sum(points for _, _, points in chunks) == POINTS, "Fixture chunk counts do not match")
    require(len(chunks) > 1 and largest > MAX_RANGE, "Fixture lacks a large candidate in a multi-chunk selection")
    require(max(points * RECORD_LENGTH for _, _, points in chunks) > MAX_RANGE,
            "Fixture does not also exceed the decoded group limit")
    expected = [(start, min(start + MAX_RANGE, offset + length))
                for offset, length, _ in chunks for start in range(offset, offset + length, MAX_RANGE)]
    first_point = chunks[0][0]
    last_point = chunks[-1][0] + chunks[-1][1]
    baseline = pipeline(cli, work, "local", copc, 1)
    requests = []
    with ThreadingHTTPServer(("127.0.0.1", 0), range_handler(copc, requests)) as server:
        host, port = server.server_address
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            for workers in (1, 4):
                start = len(requests)
                remote = pipeline(cli, work, f"http-{workers}", f"http://{host}:{port}/entropy.copc.laz", workers)
                require(all(cmp(a, b, shallow=False) for a, b in zip(baseline, remote)),
                        f"Local and HTTP outputs differ at {workers} workers")
                point_requests = [(low, high) for low, high in requests[start:]
                                  if low < last_point and high > first_point]
                require(point_requests == expected, f"Unexpected serial point ranges at {workers} workers")
        finally:
            server.shutdown()
            thread.join()
    print(f"{POINTS:,} points, {len(chunks)} chunks, largest {largest:,} bytes, {len(expected)} point GETs")
    print("Local and HTTP LAS and JSON match bytewise with one and four requested workers at -Xmx512m")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pdal", type=Path, help="path to the PDAL 2.10.2 executable")
    parser.add_argument("--cli", type=Path, default=Path("build/install/pointcloud/bin/pointcloud"))
    parser.add_argument("--work", type=Path, default=Path(".cache/copc-http-memory"))
    args = parser.parse_args()
    require("pdal 2.10.2" in run([args.pdal.resolve(), "--version"]).stdout, "Expected PDAL 2.10.2")
    args.work.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="run-", dir=args.work.resolve()) as work:
        check(args.pdal.resolve(), args.cli.resolve(), Path(work))


if __name__ == "__main__":
    main()
