"""Verify XYZ voxel thinning against PDAL 2.10.2 and optionally time both CLIs."""

import argparse
from collections import Counter
from contextlib import closing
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
projection_and_other_vlrs = REFERENCE["projection_and_other_vlrs"]
ENV = dict(os.environ, JAVA_OPTS="-Xmx512m", LC_ALL="C")
VARIANTS = (("java", 1), ("pdal", 1), ("java", 4), ("pdal", 4))
ROUNDS = 5
VOXEL = "filters.voxelcenternearestneighbor"


class Profile(NamedTuple):
    name: str
    source: Path
    points: int
    cell: float
    selected: int
    prefix: tuple = ()


class Job(NamedTuple):
    target: Path
    metadata: Path
    command: tuple


def prepare_run(args, directory, profile, engine, workers, *, thinning=True, diagnostics=False):
    directory.mkdir(parents=True, exist_ok=True)
    target, metadata, config = (directory / name for name in ("output.las", "metadata.json", "pipeline.json"))
    stages = [{"type": "readers.las", "filename": str(profile.source)}, *profile.prefix]
    if thinning:
        stages.append({"type": VOXEL, "cell": profile.cell})
    stages.append({"type": "writers.las", "filename": str(target), "forward": "all", "extra_dims": "all",
                   "compression": False})
    config.write_text(json.dumps({"pipeline": stages}, indent=2) + "\n")
    if engine == "java":
        command = [args.cli, *(["--diagnostics"] if diagnostics else []), "pipeline", config, "--metadata", metadata,
                   "--laz-workers", workers]
    else:
        command = [args.pdal, "pipeline", config, "--metadata", metadata, "--nostream" if thinning else "--stream",
                   f"--readers.las.threads={workers}"]
    return Job(target, metadata, tuple(map(str, command)))


def las_layout(path, expected_count):
    with path.open("rb") as stream:
        header = read_las_header(stream)
    offset = struct.unpack_from("<I", header, 96)[0]
    length, count = struct.unpack_from("<HI", header, 105)
    require(header[24:26] == b"\x01\x02" and header[104] == 3 and length == 34 and count == expected_count
            and path.stat().st_size == offset + count * length, f"Unexpected uncompressed LAS layout in {path}")
    return offset, length, header[131:179]


def records(path, expected_count):
    offset, length, _ = las_layout(path, expected_count)
    with path.open("rb") as stream:
        stream.seek(offset)
        while block := stream.read(8192 * length):
            for start in range(0, len(block), length):
                yield block[start:start + length]


def verify_source_order(target, count, source, source_count):
    with closing(records(target, count)) as wanted, closing(records(source, source_count)) as originals:
        point = next(wanted, None)
        for original in originals:
            if point == original:
                point = next(wanted, None)
                if point is None:
                    break
        require(point is None, f"{target}: selected LAS records do not form a subsequence of the source")


def verify_metadata(profile, engine, job, selected=None):
    if selected is None:
        selected = profile.selected
    las_layout(job.target, selected)
    metadata = json.loads(job.metadata.read_text())
    if engine == "java":
        require((metadata["pointsRead"], metadata["pointsSelected"], metadata["pointsWritten"])
                == (profile.points, selected, selected), f"Unexpected Java point counts in {job.metadata}")
    else:
        require(metadata["stages"]["readers.las"]["count"] == profile.points,
                f"Unexpected PDAL input point count in {job.metadata}")


def spatial_reference(pdal, source):
    result = execute([str(pdal), "info", "--summary", "--driver=readers.las", str(source)], ENV)
    srs = json.loads(result.stdout)["summary"].get("srs", {})
    definition = srs.get("json", {})
    if isinstance(definition, str):
        definition = json.loads(definition)
    require(definition.get("id") == {"authority": "EPSG", "code": 2056},
            f"{source}: PDAL did not identify EPSG:2056. Check PROJ_DATA.\n{result.stderr}")
    return srs


def prepare_las(args, work, profile, count):
    job = prepare_run(args, work, profile, "pdal", 1, thinning=False)
    execute(job.command, ENV)
    verify_metadata(profile, "pdal", job, selected=count)
    return job.target


def acceptance(args, work, profile, source_las, variants=VARIANTS):
    jobs = {}
    source_srs = spatial_reference(args.pdal, profile.source)
    with profile.source.open("rb") as stream:
        source_header = read_las_header(stream)
    for engine, workers in variants:
        job = prepare_run(args, work / f"{engine}-{workers}", profile, engine, workers)
        execute(job.command, ENV)
        verify_metadata(profile, engine, job)
        _, _, quantization = las_layout(job.target, profile.selected)
        require(struct.unpack("<6d", quantization) == struct.unpack_from("<6d", source_header, 131),
                f"{job.target}: LAS scale or offset differs from the source")
        require(spatial_reference(args.pdal, job.target) == source_srs,
                f"{job.target}: declared CRS differs from the source")
        jobs[engine, workers] = job
    serial = jobs["java", 1]
    if ("java", 4) in jobs:
        parallel = jobs["java", 4]
        require(filecmp.cmp(serial.target, parallel.target, shallow=False)
                and serial.metadata.read_bytes() == parallel.metadata.read_bytes(),
                f"{profile.name}: serial and parallel Java outputs differ")
    require(projection_and_other_vlrs(serial.target) == projection_and_other_vlrs(profile.source),
            f"{profile.name}: Java VLR payloads differ from the source")
    verify_source_order(serial.target, profile.selected, source_las, profile.points)
    java_points = Counter(records(serial.target, profile.selected))
    for (engine, workers), job in jobs.items():
        if engine == "pdal":
            pdal_points = Counter(records(job.target, profile.selected))
            require(java_points == pdal_points, f"{profile.name}: raw record multiset differs from PDAL with {workers} workers")
    print(f"{profile.name}: {profile.selected:,} raw records match PDAL, Java source order and EPSG:2056 verified",
          flush=True)
    return jobs


def benchmark(args, work, profiles, accepted):
    args.benchmark_csv.parent.mkdir(parents=True, exist_ok=True)
    with args.benchmark_csv.open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(("profile", "round", "position", "engine", "reader_workers", "points_read", "points_written",
                         "wall_s", "user_s", "system_s", "peak_rss_bytes", "points_per_s", "minima_s", "selection_s",
                         "output_s", "loadavg_1m_before", "loadavg_1m_after"))
        for profile in profiles:
            with profile.source.open("rb") as source:
                while source.read(1 << 20):
                    pass
            references = accepted[profile.name]
            variants = tuple(references)
            samples = {variant: [] for variant in variants}
            for index in range(ROUNDS):
                start = index % len(variants)
                order = variants[start:] + variants[:start]
                for position, (engine, workers) in enumerate(order, 1):
                    with tempfile.TemporaryDirectory(dir=work) as scratch:
                        job = prepare_run(args, Path(scratch), profile, engine, workers, diagnostics=engine == "java")
                        before = os.getloadavg()[0]
                        started = time.perf_counter_ns()
                        result = execute(["/usr/bin/time", "-lp", *job.command], ENV)
                        wall = (time.perf_counter_ns() - started) / 1e9
                        after = os.getloadavg()[0]
                        _, user, system, rss = timing(result.stderr)
                        phase_times = (None, None, None)
                        if engine == "java":
                            match = re.search(r"^voxel phase times \(ns\): minima=(\d+) selection=(\d+) output=(\d+)$",
                                              result.stderr, re.MULTILINE)
                            require(match, f"Missing Java voxel phase timings:\n{result.stderr}")
                            phase_times = tuple(int(n) / 1e9 for n in match.groups())
                        verify_metadata(profile, engine, job)
                        reference = references[engine, workers]
                        require(filecmp.cmp(job.target, reference.target, shallow=False),
                                f"Timed {profile.name} {engine}-{workers} LAS differs from the accepted output")
                        if engine == "java":
                            require(job.metadata.read_bytes() == reference.metadata.read_bytes(),
                                    f"Timed {profile.name} Java metadata differs from the accepted metadata")
                        writer.writerow((profile.name, index + 1, position, engine, workers, profile.points,
                                         profile.selected, f"{wall:.9f}", user, system, rss, f"{profile.points / wall:.1f}",
                                         *phase_times, f"{before:.3f}", f"{after:.3f}"))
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
    parser.add_argument("--work", type=Path, default=Path(".cache/voxel"))
    parser.add_argument("--benchmark-csv", type=Path, help="also run 40 full LAZ and 10 cropped LAS timed trials")
    args = parser.parse_args()
    args.pdal, args.cli, args.data, args.work = (path.resolve() for path in (args.pdal, args.cli, args.data, args.work))
    version = execute([str(args.pdal), "--version"], ENV).stdout
    require(re.search(r"^pdal 2\.10\.2(?:\s|$)", version, re.MULTILINE), f"Expected PDAL 2.10.2:\n{version}")
    require(not args.benchmark_csv or platform.system() == "Darwin", "Timing requires macOS /usr/bin/time -lp")
    riedholz = Profile("riedholz-laz", args.data / "so-2019-riedholz.laz", 7_327_607, 1, 842_114)
    forest = Profile("forest-laz", args.data / "so-2019.laz", 14_566_627, 2, 614_242)
    for profile, size in ((riedholz, 30_303_122), (forest, 83_247_722)):
        REFERENCE["inspect_input"](profile.source, size, profile.points, 3, 34)
    example = Path(__file__).resolve().parents[1] / "examples/raster-percentiles-riedholz.json"
    expression = next(stage for stage in json.loads(example.read_text())["pipeline"]
                      if stage["type"] == "filters.expression")
    crop = riedholz._replace(name="riedholz-crop-laz", cell=0.5, selected=314_988, prefix=(expression,))

    args.work.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="run-", dir=args.work))
    print(f"Voxel artifacts: {work}", flush=True)
    prepared_count = 599_763
    prepared = Profile("riedholz-crop-las", prepare_las(args, work / "prepared", crop, prepared_count), prepared_count,
                       crop.cell, crop.selected)
    accepted = {}
    with tempfile.TemporaryDirectory(dir=work) as scratch:
        for profile in (riedholz, forest):
            source_las = prepare_las(args, Path(scratch) / profile.name, profile, profile.points)
            accepted[profile.name] = acceptance(args, work / profile.name, profile, source_las)
            if profile == riedholz:
                accepted[crop.name] = acceptance(args, work / crop.name, crop, source_las)
            source_las.unlink()
    prepared_jobs = acceptance(args, work / prepared.name, prepared, prepared.source, variants=VARIANTS[:2])
    accepted[prepared.name] = prepared_jobs
    REFERENCE["compare_las"](prepared_jobs["java", 1].target, accepted[crop.name]["java", 1].target, prepared.selected)
    if args.benchmark_csv:
        print(f"Starting timings on {platform.platform()}, {os.cpu_count()} logical CPUs, load {os.getloadavg()}", flush=True)
        benchmark(args, work, (riedholz, forest, prepared), accepted)


if __name__ == "__main__":
    main()
