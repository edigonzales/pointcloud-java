"""Exercise the occupied-voxel and retained-record limits under -Xmx512m."""

import argparse
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile


def make_las(path, count, stride):
    header = bytearray(227)
    header[:4] = b"LASF"
    header[24:26] = bytes((1, 2))
    struct.pack_into("<HIIBH", header, 94, len(header), len(header), 0, 0, stride)
    struct.pack_into("<6I", header, 107, count, count, 0, 0, 0, 0)
    struct.pack_into("<6d", header, 131, 1, 1, 1, 0, 0, 0)
    struct.pack_into("<d", header, 179, count - 1)
    capacity = min(32_768, (8 << 20) // stride)
    block = bytearray(capacity * stride)
    with path.open("wb") as output:
        output.write(header)
        for start in range(0, count, capacity):
            size = min(capacity, count - start)
            for offset in range(size):
                # One point per unit voxel along X, with a valid first/only return.
                struct.pack_into("<iiiHBBbBH", block, offset * stride, start + offset, 0, 0, 0, 9, 2, 0, 0, 0)
            output.write(memoryview(block)[:size * stride])


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(cli, work, source, name, expression=None):
    config, target, metadata = (work / f"{name}.{suffix}" for suffix in ("json", "las", "metadata.json"))
    stages = [str(source)]
    if expression is not None:
        stages.append({"type": "filters.expression", "expression": expression})
    stages.extend([{"type": "filters.voxelcenternearestneighbor"},
                   {"type": "writers.las", "filename": str(target), "forward": "all", "extra_dims": "all"}])
    config.write_text(json.dumps(stages))
    result = subprocess.run([cli, "pipeline", config, "--metadata", metadata], capture_output=True, text=True,
                            env=dict(os.environ, JAVA_OPTS="-Xmx512m"))
    return result, target, metadata


def check(cli, work, name, stride, limit, error_terms):
    source = work / f"{name}-input.las"
    make_las(source, limit + 1, stride)
    complete, target, metadata = run(cli, work, source, f"{name}-at-limit", f"X < {limit}")
    require(complete.returncode == 0, complete.stderr)
    counts = json.loads(metadata.read_text())
    require([counts[key] for key in ("pointsRead", "pointsSelected", "pointsWritten")] == [limit + 1, limit, limit],
            f"{name} has wrong point counts: {counts}")
    require(target.stat().st_size == 227 + limit * stride, f"{name} has wrong LAS size")
    print(f"{name}: {limit:,} voxels of {stride:,} bytes at the limit under -Xmx512m", flush=True)

    failure, target, metadata = run(cli, work, source, f"{name}-over-limit")
    require(failure.returncode != 0 and "filters.voxelcenternearestneighbor" in failure.stderr
            and any(term in failure.stderr for term in error_terms), failure.stderr)
    require(not target.exists() and not metadata.exists() and not list(work.glob("*.part")),
            f"{name} left partial output")
    print(failure.stderr.strip(), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cli", type=Path, default=Path("build/install/pointcloud/bin/pointcloud"))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="pointcloud-voxel-memory-") as scratch:
        work = Path(scratch)
        check(args.cli, work, "voxel-count", 20, 1_000_000, ("1000000", "1,000,000"))
        check(args.cli, work, "record-budget", 8192, (128 << 20) // 8192, ("128 MiB", "134217728"))


if __name__ == "__main__":
    main()
