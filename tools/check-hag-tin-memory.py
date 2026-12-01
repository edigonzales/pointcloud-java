"""Check the ground-record limit for filters.hag_tin under -Xmx512m."""

import argparse
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile


SIDE = 1000
GROUND = SIDE * SIDE
RECORD = struct.Struct("<iiiHBBbBH")


def make_las(path):
    header = bytearray(227)
    header[:4] = b"LASF"
    header[24:26] = bytes((1, 2))
    struct.pack_into("<HIIBH", header, 94, len(header), len(header), 0, 0, RECORD.size)
    struct.pack_into("<6I", header, 107, GROUND + 2, GROUND + 2, 0, 0, 0, 0)
    struct.pack_into("<6d", header, 131, .5, .5, .5, 2594100, 1227600, 700)
    struct.pack_into("<6d", header, 179, 2594100 + SIDE - 1, 2594100,
                     1227600 + SIDE - 1, 1227600, 700 + 3 * (SIDE - 1), 700)
    row = bytearray(SIDE * RECORD.size)
    with path.open("wb") as output:
        output.write(header)
        for iy in range(SIDE):
            y = 2 * iy
            for ix in range(SIDE):
                x = 2 * ix
                RECORD.pack_into(row, ix * RECORD.size, x, y, x + 2 * y, 1, 9, 2, 0, 0, 0)
            output.write(row)
        # A non-ground query between grid vertices has 2 m HAG over the plane.
        mid = SIDE + 1
        output.write(RECORD.pack(mid, mid, 3 * mid + 4, 1, 9, 3, 0, 0, 0))
        # This record counts toward the cap even though its coordinates duplicate the first support.
        output.write(RECORD.pack(0, 0, 0, 0, 9, 2, 0, 0, 0))


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(cli, work, input_path, name, include_duplicate):
    config, target, metadata = (work / f"{name}.{suffix}" for suffix in ("json", "las", "metadata.json"))
    stages = [str(input_path)]
    if not include_duplicate:
        stages.append({"type": "filters.expression", "expression": "Intensity > 0"})
    stages.extend([
        {"type": "filters.hag_tin"},
        {"type": "filters.expression", "expression": "Classification != 2"},
        {"type": "writers.las", "filename": str(target), "forward": "all", "extra_dims": "HeightAboveGround=double"},
    ])
    config.write_text(json.dumps(stages))
    result = subprocess.run([cli, "--diagnostics", "pipeline", config, "--metadata", metadata], capture_output=True,
                            text=True, env=dict(os.environ, JAVA_OPTS="-Xmx512m"), timeout=120)
    return result, target, metadata


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cli", type=Path, default=Path("build/install/pointcloud/bin/pointcloud"))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="pointcloud-hag-tin-memory-") as scratch:
        work = Path(scratch)
        input_path = work / "million.las"
        make_las(input_path)
        success, target, metadata = run(args.cli, work, input_path, "at-limit", False)
        require(success.returncode == 0, success.stderr)
        counts = json.loads(metadata.read_text())
        require([counts[k] for k in ("pointsRead", "pointsSelected", "pointsWritten")] == [GROUND + 2, 1, 1],
                f"Unexpected pipeline counts: {counts}")
        require(counts['hagTin'] == {"groundPoints": GROUND, "uniqueGroundPoints": GROUND, "pointsWithoutSupport": 0},
                f"Unexpected TIN counts: {counts}")
        output = target.read_bytes()
        point_start = struct.unpack_from("<I", output, 96)[0]
        record_length = struct.unpack_from("<H", output, 105)[0]
        require(record_length == RECORD.size + 8, f"Unexpected LAS record length: {record_length}")
        require(struct.unpack_from("<d", output, point_start + RECORD.size)[0] == 2,
                "Wrong height over the analytic plane")
        print(f"{GROUND:,} unique ground supports and verified HAG under -Xmx512m", flush=True)
        failure, target, metadata = run(args.cli, work, input_path, "over-limit", True)
        require(failure.returncode == 2 and "filters.hag_tin" in failure.stderr
                and any(limit in failure.stderr for limit in ("1000000", "1,000,000", "1’000’000")), failure.stderr)
        require(not target.exists() and not metadata.exists() and not list(work.glob("*.part")),
                "An output was left after exceeding the support limit")
        print(f"{GROUND + 1:,} ground records including a duplicate rejected before publication", flush=True)


if __name__ == "__main__":
    main()
