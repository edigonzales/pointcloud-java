"""Exercise the four-million-record cap of filters.radius_outlier under -Xmx512m."""

import argparse
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile


SIDE = 2000
LIMIT = SIDE * SIDE
RECORD = struct.Struct("<iiiHBBbBH")
ISOLATED = RECORD.pack(2 * SIDE + 20, 2 * SIDE + 20, 0, 5, 9, 3, 0, 0, 0)


def make_las(path):
    header = bytearray(227)
    header[:4] = b"LASF"
    header[24:26] = bytes((1, 2))
    struct.pack_into("<HIIBH", header, 94, len(header), len(header), 0, 0, RECORD.size)
    struct.pack_into("<6I", header, 107, LIMIT + 1, LIMIT + 1, 0, 0, 0, 0)
    struct.pack_into("<6d", header, 131, .5, .5, .5, 2594100, 1227600, 700)
    struct.pack_into("<6d", header, 179, 2594100 + SIDE + 10, 2594100,
                     1227600 + SIDE + 10, 1227600, 700, 700)
    row = bytearray(SIDE * RECORD.size)
    with path.open("wb") as output:
        output.write(header)
        for iy in range(SIDE):
            for ix in range(SIDE):
                RECORD.pack_into(row, ix * RECORD.size, 2 * ix, 2 * iy, 0, 1, 9, 2, 0, 0, 0)
            output.write(row if iy + 1 < SIDE else row[:-RECORD.size])
        output.write(ISOLATED)
        # This duplicate still reaches the stage unless the prefix drops it.
        output.write(RECORD.pack(0, 0, 0, 0, 9, 2, 0, 0, 0))


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(cli, work, source, name, include_duplicate):
    config, target, metadata = (work / f"{name}.{suffix}" for suffix in ("json", "las", "metadata.json"))
    stages = [str(source)]
    if not include_duplicate:
        stages.append({"type": "filters.expression", "expression": "Intensity > 0"})
    stages.extend([
        {"type": "filters.radius_outlier", "radius": 1.1, "min_k": 2},
        {"type": "filters.expression", "expression": "Outlier == 1"},
        {"type": "writers.las", "filename": str(target), "forward": "all", "extra_dims": "Outlier=uint8"},
    ])
    config.write_text(json.dumps(stages))
    process = subprocess.run([cli, "--diagnostics", "pipeline", config, "--metadata", metadata],
                             capture_output=True, text=True, env=dict(os.environ, JAVA_OPTS="-Xmx512m"), timeout=120)
    return process, target, metadata


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cli", type=Path, default=Path("build/install/pointcloud/bin/pointcloud"))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="pointcloud-radius-outlier-memory-") as scratch:
        work = Path(scratch)
        source = work / "four-million.las"
        make_las(source)

        process, target, metadata = run(args.cli, work, source, "at-limit", False)
        require(process.returncode == 0, process.stderr)
        counts = json.loads(metadata.read_text())
        require([counts[key] for key in ("pointsRead", "pointsSelected", "pointsWritten")] == [LIMIT + 1, 1, 1],
                f"Unexpected pipeline counts: {counts}")
        require(counts["outlier"] == {"pointsEvaluated": LIMIT, "pointsMarked": 1},
                f"Unexpected outlier counts: {counts}")
        output = target.read_bytes()
        point_start = struct.unpack_from("<I", output, 96)[0]
        require(struct.unpack_from("<H", output, 105)[0] == RECORD.size + 1, "Wrong LAS point record length")
        require(output[point_start:] == ISOLATED + b"\x01", "The isolated original record and its mark changed")
        print(f"{LIMIT:,} points and the expected isolated record marked under -Xmx512m", flush=True)

        process, target, metadata = run(args.cli, work, source, "over-limit", True)
        require(process.returncode == 2 and "filters.radius_outlier" in process.stderr
                and any(limit in process.stderr for limit in ("4000000", "4,000,000", "4’000’000")), process.stderr)
        require(not target.exists() and not metadata.exists() and not list(work.glob("*.part")),
                "An output was left after exceeding the four-million-record cap")
        print(f"{LIMIT + 1:,} records including a duplicate rejected before publication", flush=True)


if __name__ == "__main__":
    main()
