"""Verify local COPC bounds against whole-file crop and PDAL 2.10.2."""

import argparse
from collections import Counter
import csv
import filecmp
import json
import os
from pathlib import Path
import platform
import re
import runpy
import statistics
import struct
import tempfile
import time
from typing import NamedTuple


REFERENCE = runpy.run_path(str(Path(__file__).with_name("check-parallel-data.py")))
require = REFERENCE["require"]
execute = REFERENCE["execute"]
timing = REFERENCE["timing"]
read_las_header = REFERENCE["read_las_header"]
ENV = dict(os.environ, JAVA_OPTS="-Xmx512m", LC_ALL="C")
VARIANTS = tuple((engine, workers) for workers in (1, 4)
                 for engine in ("java-full", "java-copc", "pdal-copc"))
ROUNDS = 5
WARM_BLOCK = 1 << 20
COPC_DIAGNOSTICS = re.compile(r"^COPC bounds: chunks=(\d+) points=(\d+) bytes=(\d+)$", re.MULTILINE)


class Profile(NamedTuple):
    name: str
    source: Path
    size: int
    points: int
    point_format: int
    record_length: int
    bounds: str
    selected: int
    crs: tuple
    candidates: tuple


class Run(NamedTuple):
    output: Path
    metadata: Path
    command: tuple


def prepare_run(args, directory, profile, engine, workers):
    directory.mkdir(parents=True, exist_ok=True)
    output, metadata, config = (directory / name for name in ("output.las", "metadata.json", "pipeline.json"))
    reader = {"type": "readers.copc", "filename": str(profile.source), "bounds": profile.bounds}
    stages = [reader]
    if engine == "java-full":
        stages = [{"type": "readers.las", "filename": str(profile.source)},
                  {"type": "filters.crop", "bounds": profile.bounds}]
    writer = {"type": "writers.las", "filename": str(output), "forward": "all", "extra_dims": "all",
              "compression": False}
    if engine == "pdal-copc":
        reader["requests"] = workers
        command = [args.pdal, "pipeline", config, "--stream", "--metadata", metadata]
    else:
        command = [args.cli, "--diagnostics", "pipeline", config, "--laz-workers", workers, "--metadata", metadata]
    config.write_text(json.dumps({"pipeline": [*stages, writer]}, indent=2) + "\n")
    return Run(output, metadata, tuple(map(str, command)))


def verify_output(profile, engine, run, quantization, stderr):
    with run.output.open("rb") as stream:
        header = read_las_header(stream)
    offset = struct.unpack_from("<I", header, 96)[0]
    record_length = struct.unpack_from("<H", header, 105)[0]
    count = struct.unpack_from("<Q", header, 247)[0]
    evlr_offset, evlr_count = struct.unpack_from("<QI", header, 235)
    data_end = offset + count * record_length
    file_end = run.output.stat().st_size
    require(header[24:26] == b"\x01\x04" and header[104] == profile.point_format
            and (record_length, count) == (profile.record_length, profile.selected)
            and header[107:131] == bytes(24) and 375 <= offset <= data_end <= file_end
            and (evlr_offset == data_end if evlr_count else evlr_offset == 0 and data_end == file_end),
            f"Unexpected uncompressed LAS layout in {run.output}")
    require(struct.unpack_from("<6d", header, 131) == quantization, f"Quantization differs in {run.output}")

    reported = json.loads(run.metadata.read_text())
    if engine == "pdal-copc":
        require(reported["stages"]["readers.copc"]["count"] == profile.points,
                f"{run.metadata}: PDAL COPC metadata must count the source file")
    else:
        points_read = profile.points if engine == "java-full" else profile.selected
        require((reported["pointsRead"], reported["pointsSelected"], reported["pointsWritten"])
                == (points_read, profile.selected, profile.selected),
                f"{run.metadata}: Java point counts differ")
    if engine != "java-copc":
        return None
    candidates = COPC_DIAGNOSTICS.findall(stderr)
    require(len(candidates) == 1, f"Expected one COPC index diagnostic:\n{stderr}")
    candidates = tuple(map(int, candidates[0]))
    require(candidates == profile.candidates,
            f"{profile.name}: expected COPC chunks, points, bytes {profile.candidates}, actual {candidates}")
    return candidates


def records(path, profile):
    with path.open("rb") as stream:
        header = read_las_header(stream)
        stream.seek(struct.unpack_from("<I", header, 96)[0])
        for offset in range(0, profile.selected, 8192):
            size = min(8192, profile.selected - offset) * profile.record_length
            block = stream.read(size)
            require(len(block) == size, f"Truncated point data in {path}")
            for start in range(0, len(block), profile.record_length):
                yield block[start:start + profile.record_length]


def spatial_reference(pdal, path, expected_crs):
    report = execute([str(pdal), "info", "--summary", "--driver=readers.las", str(path)], ENV)
    srs = json.loads(report.stdout)["summary"].get("srs", {})
    definition = srs.get("json", {})
    if isinstance(definition, str):
        definition = json.loads(definition)
    systems = definition.get("components", [definition])
    actual = tuple((system.get("id", {}).get("authority"), system.get("id", {}).get("code")) for system in systems)
    require(actual == tuple(("EPSG", code) for code in expected_crs),
            f"{path}: unexpected CRS {actual}. Check PROJ_DATA.\n{report.stderr}")
    return srs


def require_same_output(profile, engine, run, java_baseline, reference_points):
    if engine == "pdal-copc":
        require(Counter(records(run.output, profile)) == reference_points,
                f"{run.output}: raw record multiset differs from Java full scan with crop")
    else:
        require(filecmp.cmp(run.output, java_baseline, shallow=False),
                f"{run.output}: Java LAS differs from full scan with crop")


def acceptance(args, work, profile, quantization):
    source_srs = spatial_reference(args.pdal, profile.source, profile.crs)
    baseline = None
    reference_points = None
    metadata_by_engine = {}
    for engine, workers in VARIANTS:
        run = prepare_run(args, work / f"{engine}-{workers}", profile, engine, workers)
        result = execute(run.command, ENV)
        candidates = verify_output(profile, engine, run, quantization, result.stderr)
        require(spatial_reference(args.pdal, run.output, profile.crs) == source_srs,
                f"{run.output}: CRS differs from source")
        if baseline is None:
            baseline = run.output
            reference_points = Counter(records(baseline, profile))
        require_same_output(profile, engine, run, baseline, reference_points)
        if engine != "pdal-copc":
            reported = run.metadata.read_bytes()
            require(metadata_by_engine.setdefault(engine, reported) == reported,
                    f"{run.metadata}: Java output metadata differs between one and four workers")
        if candidates:
            print(f"{profile.name} Java {workers}: {candidates[0]:,} chunks, {candidates[1]:,} candidate points, "
                  f"{candidates[2]:,} compressed bytes", flush=True)
        print(f"{profile.name} {engine}-{workers}: {profile.selected:,} raw records and CRS verified", flush=True)
    return baseline


def benchmark(args, work, profiles, accepted, quantizations):
    args.benchmark_csv.parent.mkdir(parents=True, exist_ok=True)
    print(f"Starting timings on {platform.platform()}, {os.cpu_count()} logical CPUs, load {os.getloadavg()}",
          flush=True)
    with args.benchmark_csv.open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(("profile", "round", "position", "engine", "reader_workers", "source_points",
                         "points_written", "wall_s", "user_s", "system_s", "peak_rss_bytes", "candidate_chunks",
                         "candidate_points", "candidate_compressed_bytes", "loadavg_1m_before", "loadavg_1m_after"))
        for profile in profiles:
            baseline = accepted[profile.name]
            reference_points = Counter(records(baseline, profile))
            with profile.source.open("rb") as source:
                while source.read(WARM_BLOCK):
                    pass
            samples = {variant: [] for variant in VARIANTS}
            for index in range(ROUNDS):
                start = index % len(VARIANTS)
                order = VARIANTS[start:] + VARIANTS[:start]
                for position, (engine, workers) in enumerate(order, 1):
                    with tempfile.TemporaryDirectory(dir=work) as scratch:
                        run = prepare_run(args, Path(scratch), profile, engine, workers)
                        before = os.getloadavg()[0]
                        started = time.perf_counter_ns()
                        result = execute(["/usr/bin/time", "-lp", *run.command], ENV)
                        wall = (time.perf_counter_ns() - started) / 1e9
                        after = os.getloadavg()[0]
                        _, user, system, rss = timing(result.stderr)
                        candidates = verify_output(profile, engine, run, quantizations[profile.source], result.stderr)
                        require_same_output(profile, engine, run, baseline, reference_points)
                        writer.writerow((profile.name, index + 1, position, engine, workers, profile.points,
                                         profile.selected, f"{wall:.9f}", user, system, rss,
                                         *(candidates or (None, None, None)), f"{before:.3f}", f"{after:.3f}"))
                        stream.flush()
                        samples[engine, workers].append((wall, user + system, rss))
                        print(f"{profile.name} {index + 1}/{ROUNDS} {engine}-{workers}: {wall:.3f} s, "
                              f"1m load {before:.2f} → {after:.2f}", flush=True)
            for (engine, workers), runs in samples.items():
                walls, cpus, peaks = zip(*runs)
                print(f"{profile.name} {engine}-{workers}: median {statistics.median(walls):.3f} s "
                      f"({min(walls):.3f}–{max(walls):.3f}), median CPU {statistics.median(cpus):.3f} s, "
                      f"max RSS {max(peaks) / (1 << 20):.1f} MiB", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pdal", type=Path, help="path to the PDAL 2.10.2 executable")
    parser.add_argument("--cli", type=Path, default=Path("build/install/pointcloud/bin/pointcloud"))
    parser.add_argument("--data", type=Path, default=Path(".cache/test-data"))
    parser.add_argument("--work", type=Path, default=Path(".cache/copc"))
    parser.add_argument("--benchmark-csv", type=Path, help="also run 90 measured trials on the three windows")
    args = parser.parse_args()
    args.pdal, args.cli, args.data, args.work = (path.resolve() for path in (args.pdal, args.cli, args.data, args.work))
    version = execute([str(args.pdal), "--version"], ENV).stdout
    require(re.search(r"^pdal 2\.10\.2(?:\s|$)", version, re.MULTILINE), f"Expected PDAL 2.10.2:\n{version}")
    require(not args.benchmark_csv or platform.system() == "Darwin", "Timing requires macOS /usr/bin/time -lp")

    autzen = Profile("autzen", args.data / "autzen-classified.copc.laz", 81_123_042, 10_653_336, 7, 36,
                     "([636550,636850],[850650,850950])", 67_557, (2992, 6360), (10, 440_021, 3_942_505))
    stgallen = Profile("stgallen", args.data / "swisssurface3d_2024_2745-1254_2056_5728.copc.laz",
                       175_785_972, 29_053_851, 6, 30, "([2745400,2745600],[1254400,1254600])",
                       1_528_505, (2056,), (174, 3_471_709, 24_156_787))
    stgallen_xyz = stgallen._replace(name="stgallen-xyz", bounds="([2745400,2745600],[1254400,1254600],[660,700])",
                                     selected=106_001, candidates=(75, 2_950_605, 20_668_207))
    quantizations = {}
    for profile in (autzen, stgallen):
        require(profile.source.is_file(), f"Missing fixture {profile.source}. Run ./gradlew downloadTestData.")
        header = REFERENCE["inspect_input"](profile.source, profile.size, profile.points, profile.point_format,
                                             profile.record_length)
        quantizations[profile.source] = struct.unpack_from("<6d", header, 131)
    args.work.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="run-", dir=args.work))
    print(f"COPC artifacts: {work}", flush=True)
    profiles = (autzen, stgallen, stgallen_xyz)
    accepted = {profile.name: acceptance(args, work / profile.name, profile, quantizations[profile.source])
                for profile in profiles}
    if args.benchmark_csv:
        benchmark(args, work, profiles, accepted, quantizations)


if __name__ == "__main__":
    main()
