"""Check radius outlier marks against PDAL 2.10.2 on two Solothurn crops."""

import argparse
import csv
import filecmp
from itertools import zip_longest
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
read_header = REFERENCE["read_las_header"]
vlrs = REFERENCE["projection_and_other_vlrs"]
ENV = dict(os.environ, JAVA_OPTS="-Xmx512m", LC_ALL="C")
ROUNDS = 5
RADIUS = 1.003
MIN_K = 2
HALO = 2
REFERENCE_CLASS = 31
RECORD_SIZE = 34
XY = struct.Struct("<ii")
TIMINGS = re.compile(r"^Outlier phase times \(ns\): collect=(\d+) index=(\d+) mark=(\d+) replay=(\d+)$", re.MULTILINE)


class Profile(NamedTuple):
    name: str
    filename: str
    size: int
    points: int
    core: tuple
    core_count: int
    marked: int


PROFILES = (
    Profile("riedholz", "so-2019-riedholz.laz", 30_303_122, 7_327_607, (2610110, 2610310, 1232540, 1232740),
            1_242_568, 4_844),
    Profile("forest", "so-2019.laz", 83_247_722, 14_566_627, (2594100, 2594300, 1227600, 1227800),
            2_328_709, 12_128),
)


class Layout(NamedTuple):
    offset: int
    length: int
    count: int
    quantization: tuple


class Job(NamedTuple):
    output: Path
    metadata: Path
    command: tuple


def region(core, halo=0):
    west, east, south, north = core
    return f"X >= {west - halo} && X < {east + halo} && Y >= {south - halo} && Y < {north + halo}"


def expression(text):
    return {"type": "filters.expression", "expression": text}


def configure(args, directory, source, stages, engine, workers, *, extra="all", timed=False):
    directory.mkdir(parents=True, exist_ok=True)
    output, metadata, config = (directory / file for file in ("output.las", "metadata.json", "pipeline.json"))
    writer = {"type": "writers.las", "filename": str(output), "forward": "all", "compression": False}
    if engine == "java":
        writer["extra_dims"] = extra
        command = [args.cli, "--diagnostics", "pipeline", config, "--laz-workers", workers, "--metadata", metadata]
    else:
        writer.update(minor_version=2, dataformat_id=3)
        command = [args.pdal, "pipeline", config, "--nostream", f"--readers.las.threads={workers}", "--metadata", metadata]
    pipeline = [{"type": "readers.las", "filename": str(source)}, *stages,
                {"type": "writers.null"} if timed else writer]
    config.write_text(json.dumps(pipeline, indent=2) + "\n")
    return Job(output, metadata, tuple(map(str, command)))


def filter_stage(engine):
    if engine == "pdal":
        return {"type": "filters.outlier", "method": "radius", "min_k": MIN_K, "radius": RADIUS,
                "class": REFERENCE_CLASS}
    return {"type": "filters.radius_outlier", "min_k": MIN_K, "radius": RADIUS}


def las_layout(path, extra=0):
    with path.open("rb") as stream:
        header = read_header(stream)
    offset = struct.unpack_from("<I", header, 96)[0]
    length, count = struct.unpack_from("<HI", header, 105)
    require(header[24:26] == b"\x01\x02" and header[104] == 3 and length == RECORD_SIZE + extra
            and path.stat().st_size == offset + count * length,
            f"{path}: unexpected LAS 1.2 format 3 layout ({length} B, {count} points)")
    return Layout(offset, length, count, struct.unpack_from("<6d", header, 131))


def records(path, layout):
    with path.open("rb") as stream:
        stream.seek(layout.offset)
        while block := stream.read(8192 * layout.length):
            for offset in range(0, len(block), layout.length):
                yield block[offset:offset + layout.length]


def in_core(raw, quantization, core):
    x, y = XY.unpack_from(raw)
    sx, sy, _, ox, oy, _ = quantization
    west, east, south, north = core
    return west <= x * sx + ox < east and south <= y * sy + oy < north


def check_schema(pdal, source, output):
    for path in (source, output):
        cmd = [str(pdal), "info", "--summary", "--driver=readers.las", str(path)]
        srs = json.loads(execute(cmd, ENV).stdout)["summary"]["srs"]["json"]
        if isinstance(srs, str):
            srs = json.loads(srs)
        require(srs.get("id") == {"authority": "EPSG", "code": 2056}, f"{path}: expected EPSG:2056")
    spec = (b"LASF_Spec", 4)
    output_vlrs = vlrs(output)
    descriptors = [value for user, code, value in output_vlrs if (user, code) == spec]
    require([record for record in output_vlrs if record[:2] != spec] == vlrs(source), f"{output}: source VLRs changed")
    require(len(descriptors) == 1 and len(descriptors[0]) == 192 and descriptors[0][2:4] == b"\x01\x00"
            and descriptors[0][4:36].rstrip(b"\0") == b"Outlier", f"{output}: invalid UInt8 Outlier descriptor")
    cmd = [str(pdal), "info", "--schema", str(output), "--readers.las.use_eb_vlr=true"]
    schema = json.loads(execute(cmd, ENV).stdout)["schema"]["dimensions"]
    require({"name": "Outlier", "size": 1, "type": "unsigned"} in schema,
            f"{output}: PDAL failed to read Outlier as UInt8")


def check_java_counts(job, input_count, output_count, evaluated, marked, written):
    data = json.loads(job.metadata.read_text())
    require((data["pointsRead"], data["pointsSelected"], data["pointsWritten"])
            == (input_count, output_count, written), f"{job.metadata}: incorrect point counts")
    require(data["outlier"] == {"pointsEvaluated": evaluated, "pointsMarked": marked},
            f"{job.metadata}: incorrect outlier counts")


def check_marks(profile, prepared, oracle, java):
    baseline, reference, marked = las_layout(prepared), las_layout(oracle), las_layout(java, 1)
    require(baseline.quantization == reference.quantization == marked.quantization, "LAS quantization changed")
    require(marked.count == profile.core_count, f"{java}: incorrect number of points in the core")
    core_iter = records(java, marked)
    all_outliers = core_outliers = core_count = 0
    for ordinal, (raw, pdal) in enumerate(zip_longest(records(prepared, baseline), records(oracle, reference))):
        require(raw is not None and pdal is not None, "The PDAL radius reference changed the number of halo records")
        original_class = raw[15] & 31
        noise = (pdal[15] & 31) == REFERENCE_CLASS
        require(original_class != REFERENCE_CLASS, "Reserved PDAL reference class already present in the input")
        require((noise or pdal[15] == raw[15]) and pdal[15] & 224 == raw[15] & 224
                and pdal[:15] == raw[:15] and pdal[16:] == raw[16:],
                f"{oracle}: anything besides classification changed at halo record {ordinal}")
        all_outliers += noise
        if in_core(raw, baseline.quantization, profile.core):
            result = next(core_iter, None)
            require(result is not None and result[:RECORD_SIZE] == raw and result[-1] == int(noise),
                    f"{java}: original bytes or outlier mark differ at core record {core_count} (halo {ordinal})")
            core_outliers += noise
            core_count += 1
    require(next(core_iter, None) is None and core_count == profile.core_count and core_outliers == profile.marked,
            f"{profile.name}: expected {profile.marked:,} marked among {profile.core_count:,}, "
            f"got {core_outliers:,} / {core_count:,}")
    return baseline.count, all_outliers


def check_split(args, directory, prepared, whole, profile):
    west, east, south, north = profile.core
    split = 2610210
    require(west < split < east, "Split lies outside the Riedholz core")
    layout = las_layout(whole, 1)
    for name, core in (("west", (west, split, south, north)), ("east", (split, east, south, north))):
        stages = [expression(region(core, HALO)), filter_stage("java"), expression(region(core))]
        job = configure(args, directory / name, prepared, stages, "java", 4, extra="Outlier=uint8")
        execute(job.command, ENV)
        split_layout = las_layout(job.output, 1)
        require(split_layout.quantization == layout.quantization, f"{job.output}: quantization changed")
        expected = (raw for raw in records(whole, layout) if in_core(raw, layout.quantization, core))
        for ordinal, (left, right) in enumerate(zip_longest(expected, records(job.output, split_layout))):
            require(left == right, f"{job.output}: split differs at core record {ordinal}")
        print(f"Riedholz split {name}: {split_layout.count:,} records and marks match the whole core", flush=True)


def acceptance(args, directory, source, profile):
    prefix = expression(region(profile.core, HALO) + " && Withheld == 0")
    prepared = configure(args, directory / "prepared-halo", source, [prefix], "java", 4)
    execute(prepared.command, ENV)
    oracle = configure(args, directory / "pdal-reference", prepared.output, [filter_stage("pdal")], "pdal", 1)
    execute(oracle.command, ENV)
    stages = [prefix, filter_stage("java"), expression(region(profile.core))]
    jobs = [configure(args, directory / f"java-{workers}", source, stages, "java", workers, extra="Outlier=uint8")
            for workers in (1, 4)]
    for job in jobs:
        execute(job.command, ENV)
    a, b = jobs
    require(filecmp.cmp(a.output, b.output, shallow=False) and a.metadata.read_bytes() == b.metadata.read_bytes(),
            f"{profile.name}: Java LAS or JSON differs between 1 and 4 workers")
    evaluated, marked = check_marks(profile, prepared.output, oracle.output, a.output)
    check_java_counts(a, profile.points, profile.core_count, evaluated, marked, profile.core_count)
    check_schema(args.pdal, source, a.output)
    print(f"{profile.name}: {profile.marked:,} marked among {profile.core_count:,} core records. "
          f"Halo {marked:,} / {evaluated:,}. Original records, order, VLRs, EPSG:2056 and PDAL schema checked.",
          flush=True)
    if profile.name == "riedholz":
        check_split(args, directory / "split", prepared.output, a.output, profile)
    return prepared.output, evaluated, marked


def benchmark(args, writer, directory, profile, source, prepared, evaluated, marked):
    base = (("java", 1), ("pdal", 1))
    inputs = (("laz", source, profile.points, base + (("java", 4), ("pdal", 4))),
              ("las", prepared, evaluated, base))
    for file_type, input_file, count, variants in inputs:
        with input_file.open("rb") as stream:
            while stream.read(1 << 20):
                pass
        samples = {variant: [] for variant in variants}
        for iteration in range(ROUNDS):
            start = iteration % len(variants)
            for position, (engine, workers) in enumerate(variants[start:] + variants[:start], 1):
                with tempfile.TemporaryDirectory(dir=directory) as scratch:
                    mark = "Outlier == 1" if engine == "java" else f"Classification == {REFERENCE_CLASS}"
                    stages = [expression(region(profile.core, HALO) + " && Withheld == 0"), filter_stage(engine),
                              expression(region(profile.core) + " && " + mark),
                              {"type": "filters.stats", "dimensions": "X"}]
                    job = configure(args, Path(scratch), input_file, stages, engine, workers, timed=True)
                    before = os.getloadavg()[0]
                    started = time.perf_counter_ns()
                    result = execute(["/usr/bin/time", "-lp", *job.command], ENV)
                    wall = (time.perf_counter_ns() - started) / 1e9
                    after = os.getloadavg()[0]
                    _, user, system, rss = REFERENCE["timing"](result.stderr)
                    phases = (None, None, None, None)
                    if engine == "java":
                        check_java_counts(job, count, profile.marked, evaluated, marked, 0)
                        match = TIMINGS.search(result.stderr)
                        require(match, f"Missing Java radius phase timings:\n{result.stderr}")
                        phases = tuple(int(value) / 1e9 for value in match.groups())
                    else:
                        data = json.loads(job.metadata.read_text())["stages"]
                        require(data["readers.las"]["count"] == count
                                and data["filters.stats"]["statistic"][0]["count"] == profile.marked,
                                f"{job.metadata}: incorrect PDAL point counts")
                    writer.writerow((profile.name, file_type, iteration + 1, position, engine, workers, count,
                                     evaluated, profile.marked, f"{wall:.9f}", user, system, rss,
                                     *phases, f"{before:.3f}", f"{after:.3f}"))
                    samples[engine, workers].append((wall, user + system, rss))
                    print(f"{profile.name} {file_type} {iteration + 1}/{ROUNDS} {engine}-{workers}: {wall:.3f} s, "
                          f"1m load {before:.2f} → {after:.2f}", flush=True)
        for (engine, workers), measurements in samples.items():
            walls, cpu, peak = zip(*measurements)
            print(f"{profile.name} {file_type} {engine}-{workers}: median {statistics.median(walls):.3f} s "
                  f"({min(walls):.3f}–{max(walls):.3f}), median CPU {statistics.median(cpu):.3f} s, "
                  f"max RSS {max(peak) / (1 << 20):.1f} MiB", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pdal", type=Path, help="path to PDAL 2.10.2")
    parser.add_argument("--cli", type=Path, default=Path("build/install/pointcloud/bin/pointcloud"))
    parser.add_argument("--data", type=Path, default=Path(".cache/test-data"))
    parser.add_argument("--work", type=Path, default=Path(".cache/radius-outlier"))
    parser.add_argument("--benchmark-csv", type=Path, help="time 40 full LAZ and 20 prepared halo LAS runs")
    args = parser.parse_args()
    args.pdal, args.cli, args.data, args.work = (path.resolve() for path in (args.pdal, args.cli, args.data, args.work))
    version = execute([str(args.pdal), "--version"], ENV).stdout
    require(re.search(r"^pdal 2\.10\.2(?:\s|$)", version, re.MULTILINE), f"Expected PDAL 2.10.2:\n{version}")
    require(not args.benchmark_csv or platform.system() == "Darwin", "Timing requires macOS /usr/bin/time -lp")
    args.work.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="run-", dir=args.work))
    print(f"Radius outlier artifacts: {work}", flush=True)
    accepted = []
    for profile in PROFILES:
        source = args.data / profile.filename
        REFERENCE["inspect_input"](source, profile.size, profile.points, 3, RECORD_SIZE)
        accepted.append((profile, source, *acceptance(args, work / profile.name, source, profile)))
    if args.benchmark_csv:
        print(f"Starting timings on {platform.platform()}, {os.cpu_count()} logical CPUs, load {os.getloadavg()}", flush=True)
        args.benchmark_csv.parent.mkdir(parents=True, exist_ok=True)
        with args.benchmark_csv.open("w", newline="", buffering=1) as stream:
            writer = csv.writer(stream, lineterminator="\n")
            writer.writerow(("profile", "input", "round", "position", "engine", "reader_workers", "points_read",
                             "evaluated", "marked_core", "wall_s", "user_s", "system_s", "peak_rss_bytes", "collect_s",
                             "index_s", "mark_s", "replay_s", "loadavg_1m_before", "loadavg_1m_after"))
            for result in accepted:
                benchmark(args, writer, work, *result)


if __name__ == "__main__":
    main()
