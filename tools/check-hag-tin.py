"""Accept point-based HAG on Solothurn data, with optional PDAL 2.10.2 timings."""

import argparse
import csv
import filecmp
from itertools import zip_longest
import json
import math
import mmap
import os
from pathlib import Path
import platform
import re
import runpy
import shutil
import statistics
import struct
import tempfile
import time
from typing import NamedTuple


HAG = runpy.run_path(str(Path(__file__).with_name("check-hag-dem.py")))
REFERENCE = runpy.run_path(str(Path(__file__).with_name("check-parallel-data.py")))
require = REFERENCE["require"]
execute = REFERENCE["execute"]
read_header = REFERENCE["read_las_header"]
vlrs = REFERENCE["projection_and_other_vlrs"]
ENV = dict(os.environ, JAVA_OPTS="-Xmx512m", LC_ALL="C")
ROUNDS = 5
RECORD_SIZE = 34
HAG_EXTRA = "HeightAboveGround=double"
NODATA = -9999.0
HOLDOUT_CLASS = 31
DOUBLE = struct.Struct("<d")
XY = struct.Struct("<ii")
STATS = {"type": "filters.stats", "dimensions": "Z,HeightAboveGround"}
TIN_TIMINGS = re.compile(r"^HAG TIN phase times \(ns\): ground=(\d+) tin=(\d+) query=(\d+)$", re.MULTILINE)


class Profile(NamedTuple):
    name: str
    laz: str
    size: int
    points: int
    core: tuple
    halo: int
    dem: Path
    dem_area: tuple


PROFILES = (
    Profile("riedholz", "so-2019-riedholz.laz", 30_303_122, 7_327_607,
            (2610110, 2610310, 1232540, 1232740), 25, Path(".cache/height-thresholds/dem"),
            (2610109, 1232741, (202, 202))),
    Profile("forest", "so-2019.laz", 83_247_722, 14_566_627,
            (2594100, 2594300, 1227600, 1227800), 50, Path(".cache/hag-dem/dem"),
            (2593999, 1228001, (502, 502))),
)


class Layout(NamedTuple):
    offset: int
    length: int
    count: int
    quantization: tuple


class Run(NamedTuple):
    las: Path
    metadata: Path
    command: tuple


def expression(text):
    return {"type": "filters.expression", "expression": text}


def region(bounds, halo=0):
    west, east, south, north = bounds
    return f"X >= {west - halo} && X < {east + halo} && Y >= {south - halo} && Y < {north + halo}"


def input_stages(source, profile):
    stages = [{"type": "readers.las", "filename": str(source)}]
    if profile is not None:
        stages.append(expression(region(profile.core, profile.halo) + " && Withheld == 0"))
    return stages


def las_writer(path, pdal, extra=None):
    writer = {"type": "writers.las", "filename": str(path), "forward": "all", "compression": False}
    if extra is not None:
        writer["extra_dims"] = extra
    elif not pdal:
        writer["extra_dims"] = "all"
    if pdal:
        writer.update(minor_version=2, dataformat_id=3)
    return writer


def configure(args, directory, source, solver, workers, *, profile=None, cap=None, count=10,
              dem=None, holdout=False, timed=False):
    directory.mkdir(parents=True, exist_ok=True)
    las, metadata, config = (directory / filename for filename in ("output.las", "metadata.json", "pipeline.json"))
    stages = input_stages(source, profile)
    pdal = solver == "delaunay"
    if pdal:
        sampler = {"type": "filters.hag_delaunay", "count": count, "allow_extrapolation": True}
    elif solver == "dem":
        sampler = {"type": "filters.hag_dem", "raster": str(dem), "nodata_hag": NODATA}
    else:
        sampler = {"type": "filters.hag_tin", "nodata_hag": NODATA}
        if cap is not None:
            sampler["max_triangle_edge_length"] = cap
    stages.append(sampler)
    if profile is not None:
        classes = f"Classification == {HOLDOUT_CLASS}" if holdout else "Classification >= 3 && Classification <= 5"
        stages.append(expression(region(profile.core) + " && Withheld == 0 && " + classes))
    stages.append(STATS)
    stages.append({"type": "writers.null"} if timed else las_writer(las, pdal, HAG_EXTRA))
    config.write_text(json.dumps(stages, indent=2) + "\n")
    if pdal:
        command = [args.pdal, "pipeline", config, "--nostream", f"--readers.las.threads={workers}", "--metadata", metadata]
    else:
        command = [args.cli, "--diagnostics", "pipeline", config, "--laz-workers", workers, "--metadata", metadata]
    return Run(las, metadata, tuple(map(str, command)))


def las_layout(path, with_hag=False):
    with path.open("rb") as stream:
        header = read_header(stream)
    offset = struct.unpack_from("<I", header, 96)[0]
    length, count = struct.unpack_from("<HI", header, 105)
    expected_length = RECORD_SIZE + (DOUBLE.size if with_hag else 0)
    require(header[24:26] == b"\x01\x02" and header[104] == 3 and length == expected_length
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
    x, y = x * sx + ox, y * sy + oy
    west, east, south, north = core
    return west <= x < east and south <= y < north


def core_targets(path, layout, profile, holdout=False):
    for raw in records(path, layout):
        classification = raw[15] & 31
        target = classification == HOLDOUT_CLASS if holdout else 3 <= classification <= 5
        if target and not raw[15] & 128 and in_core(raw, layout.quantization, profile.core):
            yield raw


def ground_counts(path, layout):
    ground = 0
    unique = set()
    for raw in records(path, layout):
        if raw[15] & 159 == 2:
            ground += 1
            x, y = XY.unpack_from(raw)
            unique.add((x << 32) | (y & 0xFFFFFFFF))
    return ground, len(unique)


def decode_outputs(source, source_layout, source_records, jobs):
    streams = []
    for name, job in jobs.items():
        layout = las_layout(job.las, with_hag=True)
        require(layout.quantization == source_layout.quantization, f"{job.las}: LAS quantization changed")
        streams.append(records(job.las, layout))
    result = {name: [] for name in jobs}
    for i, (raw, *points) in enumerate(zip_longest(source_records, *streams)):
        for name, point in zip(jobs, points):
            require(point is not None and raw == point[:RECORD_SIZE],
                    f"{source}: {name} raw LAS record {i} or output count differs")
            height, = DOUBLE.unpack_from(point, RECORD_SIZE)
            require(math.isfinite(height), f"{source}: {name} nonfinite HAG at point {i}")
            result[name].append(height)
    require(bool(next(iter(result.values()))), f"{source}: no target records")
    return result


def spatial_reference(args, path):
    result = execute([str(args.pdal), "info", "--summary", "--driver=readers.las", str(path)], ENV)
    srs = json.loads(result.stdout)["summary"].get("srs", {})
    definition = srs.get("json", {})
    if isinstance(definition, str):
        definition = json.loads(definition)
    require(definition.get("id") == {"authority": "EPSG", "code": 2056}, f"{path}: expected EPSG:2056")
    return srs


def check_java_las(args, original, las):
    key = (b"LASF_Spec", 4)
    records = vlrs(las)
    require([record for record in records if record[:2] != key] == vlrs(original), f"{las}: source VLRs changed")
    extra = [payload for user, code, payload in records if (user, code) == key]
    require(len(extra) == 1 and len(extra[0]) == 192 and extra[0][2:4] == b"\x0a\x00"
            and extra[0][4:36].rstrip(b"\0") == b"HeightAboveGround", f"{las}: unexpected HAG Extra Bytes descriptor")
    command = [args.pdal, "info", "--schema", las, "--readers.las.use_eb_vlr=true"]
    schema = json.loads(execute(list(map(str, command)), ENV).stdout)["schema"]["dimensions"]
    require({"name": "HeightAboveGround", "size": 8, "type": "floating"} in schema,
            f"{las}: PDAL did not read the HAG Float64 attribute")


def check_counts(job, points, queried, ground, target_missing):
    data = json.loads(job.metadata.read_text())
    require((data["pointsRead"], data["pointsSelected"], data["pointsWritten"]) == (points, queried, queried),
            f"{job.metadata}: unexpected point counts")
    report = data["hagTin"]
    require((report["groundPoints"], report["uniqueGroundPoints"]) == ground,
            f"{job.metadata}: support counts {report} differ from the raw LAS counts {ground}")
    require(target_missing <= report["pointsWithoutSupport"] <= points - ground[0],
            f"{job.metadata}: unexpected missing HAG count {report}")
    return report


def error_summary(differences):
    require(differences, "No common supported points")
    absolute = sorted(map(abs, differences))
    return {"meanSigned": statistics.fmean(differences), "medianAbs": statistics.median(absolute),
            "p95Abs": absolute[math.ceil(0.95 * len(absolute)) - 1], "maxAbs": absolute[-1]}


def compare_heights(values, first, second):
    differences = []
    different_at_threshold = 0
    for a, b in zip(values[first], values[second]):
        if a != NODATA and b != NODATA:
            differences.append(a - b)
            different_at_threshold += (a >= 2) != (b >= 2)
    return {"commonSupported": len(differences), "differentAt2m": different_at_threshold,
            **error_summary(differences)}


def summarize(values):
    return {name: {"unsupported": heights.count(NODATA), "atLeast2m": sum(z >= 2 for z in heights)}
            for name, heights in values.items()}


def report(directory, value):
    path = directory / "report.json"
    path.write_text(json.dumps(value, indent=2) + "\n")
    print(f"{directory.name}: {json.dumps(value)}", flush=True)


def plane(args, directory):
    directory.mkdir()
    source, points, configuration = (directory / name for name in ("source.las", "points.csv", "source.json"))
    # z = 400 + .5 * (x - 2600000) - .25 * (y - 1200000). Interior queries have signed residuals.
    rows = [(2600000, 1200000, 400, 2), (2600020, 1200000, 410, 2), (2600000, 1200020, 395, 2),
            (2600004, 1200004, 404.5, 3), (2600006, 1200004, 401.25, 4),
            (2600008, 1200004, 403, 5)]
    with points.open("w", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(("X", "Y", "Z", "Classification"))
        writer.writerows(rows)
    writer = las_writer(source, True)
    writer.update(scale_x=.01, scale_y=.01, scale_z=.01)
    configuration.write_text(json.dumps([{"type": "readers.text", "filename": str(points), "override_srs": "EPSG:2056"},
                                         writer]))
    execute(list(map(str, (args.pdal, "pipeline", configuration, "--stream"))), ENV)
    jobs = {solver: configure(args, directory / solver, source, solver, 1, count=3) for solver in ("tin", "delaunay")}
    for job in jobs.values():
        execute(job.command, ENV)
    layout = las_layout(source)
    values = decode_outputs(source, layout, records(source, layout), jobs)
    expected = (0, 0, 0, 3.5, -0.75, 0)
    require(all(abs(hag - exact) <= 1e-9 for actual in values.values() for hag, exact in zip(actual, expected)),
            f"Affine plane HAG differs from {expected}: {values}")
    require(max(abs(a - b) for a, b in zip(*values.values())) <= 1e-9, "Java / PDAL affine plane HAG differs")
    check_counts(jobs["tin"], len(rows), len(rows), (3, 3), 0)
    check_java_las(args, source, jobs["tin"].las)
    require(spatial_reference(args, source) == spatial_reference(args, jobs["tin"].las)
            == spatial_reference(args, jobs["delaunay"].las), "Affine plane CRS differs")
    report(directory, {"expected": expected, "heights": values})


def subset(args, directory, source, profile):
    directory.mkdir()
    las, config = directory / "halo.las", directory / "pipeline.json"
    config.write_text(json.dumps([*input_stages(source, profile), las_writer(las, True)]))
    execute(list(map(str, (args.pdal, "pipeline", config, "--stream"))), ENV)
    return las


def mark_holdout(source, layout, target, profile):
    """Mark every 20th eligible core record and exclude same-XY copies from training."""
    shutil.copyfile(source, target)
    with target.open("r+b") as stream, mmap.mmap(stream.fileno(), 0) as data:
        candidates = 0
        test = set()
        test_xy = set()
        offsets = range(layout.offset, layout.offset + layout.count * layout.length, layout.length)
        for offset in offsets:
            classification = data[offset + 15]
            require(classification & 31 not in (HOLDOUT_CLASS - 1, HOLDOUT_CLASS),
                    f"{source}: reserved holdout marker class already present")
            if classification & 159 != 2:
                continue
            coordinates = data[offset:offset + XY.size]
            if in_core(coordinates, layout.quantization, profile.core):
                candidates += 1
                if candidates % 20 == 0:
                    test.add(offset)
                    test_xy.add(coordinates)
        excluded = 0
        for offset in offsets:
            classification = data[offset + 15]
            if classification & 159 == 2 and data[offset:offset + XY.size] in test_xy:
                if offset in test:
                    data[offset + 15] = (classification & 224) | HOLDOUT_CLASS
                else:
                    data[offset + 15] = (classification & 224) | (HOLDOUT_CLASS - 1)
                    excluded += 1
    require(test, f"{source}: holdout is empty")
    return len(test), excluded


def holdout(args, directory, source, source_layout, profile, dem):
    directory.mkdir()
    input_las = directory / "holdout.las"
    selected, coincident = mark_holdout(source, source_layout, input_las, profile)
    counts = ground_counts(input_las, source_layout)
    jobs = {}
    for solver, cap in (("tin", None), ("tin", 5), ("delaunay", None), ("dem", None)):
        name = "tin-5m" if cap is not None else solver
        jobs[name] = configure(args, directory / name, input_las, solver, 1, profile=profile, holdout=True, cap=cap, dem=dem)
        execute(jobs[name].command, ENV)
    targets = core_targets(input_las, source_layout, profile, holdout=True)
    values = decode_outputs(input_las, source_layout, targets, jobs)
    result = {"heldOut": selected, "coincidentGroundExcluded": coincident, "support": {}}
    for name in values:
        heights = values[name]
        require(len(heights) == selected, f"{profile.name}: holdout point count differs")
        residuals = [height for height in heights if height != NODATA]
        result[name] = {"supported": len(residuals), "unsupported": selected - len(residuals),
                        **error_summary(residuals)}
    for name in ("tin", "tin-5m"):
        result["support"][name] = check_counts(jobs[name], source_layout.count, selected, counts, result[name]["unsupported"])
    report(directory, result)


def acceptance(args, directory, source, profile):
    directory.mkdir()
    area = HAG["Area"](profile.name, profile.laz, profile.points, *profile.dem_area)
    dem_args = argparse.Namespace(dem_dir=profile.dem.resolve(), gdal=args.gdal, swissalti3d=False)
    dem = HAG["prepare_dem"](dem_args, area, directory)
    prepared = subset(args, directory / "prepare", source, profile)
    prepared_layout = las_layout(prepared)
    counts = ground_counts(prepared, prepared_layout)
    require(0 < counts[1] <= counts[0] < prepared_layout.count < profile.points, f"{profile.name}: bad ground support")
    jobs = {}
    for cap, workers in ((None, 1), (None, 4), (5, 1), (5, 4)):
        name = f"tin-{workers}" if cap is None else f"tin-5m-{workers}"
        jobs[name] = configure(args, directory / name, source, "tin", workers, profile=profile, cap=cap)
        execute(jobs[name].command, ENV)
    for name in ("tin", "tin-5m"):
        serial, parallel = jobs.pop(f"{name}-1"), jobs.pop(f"{name}-4")
        require(filecmp.cmp(serial.las, parallel.las, shallow=False)
                and serial.metadata.read_bytes() == parallel.metadata.read_bytes(),
                f"{profile.name} {name}: Java LAS or JSON differs between 1 and 4 workers")
        jobs[name] = serial
    for solver in ("delaunay", "dem"):
        jobs[solver] = configure(args, directory / solver, source, solver, 1, profile=profile, dem=dem)
        execute(jobs[solver].command, ENV)
    targets = core_targets(prepared, prepared_layout, profile)
    values = decode_outputs(prepared, prepared_layout, targets, jobs)
    selected = len(values["tin"])
    require(all(b == NODATA or a == b for a, b in zip(values["tin"], values["tin-5m"])),
            f"{profile.name}: the edge limit changed a supported height")
    srs = spatial_reference(args, source)
    for job in jobs.values():
        require(srs == spatial_reference(args, job.las), f"{job.las}: source CRS changed")
    check_java_las(args, source, jobs["tin"].las)
    result = {"sourcePoints": profile.points, "haloPoints": prepared_layout.count, "coreVegetation": selected,
              "class3To5": summarize(values), "comparisons": {}, "support": {}}
    for name in ("tin", "tin-5m"):
        result["support"][name] = check_counts(jobs[name], profile.points, selected, counts, values[name].count(NODATA))
        for reference in ("delaunay", "dem"):
            result["comparisons"][f"{name}-vs-{reference}"] = compare_heights(values, name, reference)
    report(directory, result)
    holdout(args, directory / "holdout", prepared, prepared_layout, profile, dem)
    return prepared, prepared_layout.count, result, jobs


def statistics_for(job, solver):
    data = json.loads(job.metadata.read_text())
    if solver == "delaunay":
        return data["stages"]["filters.stats"]["statistic"]
    return data["statistics"]


def benchmark(args, writer, directory, profile, source, prepared, points, result, accepted):
    variants = (("tin", 1), ("delaunay", 1))
    profiles = (("laz", source, profile.points, variants + (("tin", 4), ("delaunay", 4))),
                ("las", prepared, points, variants))
    selected = result["coreVegetation"]
    reference = {solver: statistics_for(accepted[solver], solver) for solver in ("tin", "delaunay")}
    for source_type, input_file, input_count, variants in profiles:
        with input_file.open("rb") as stream:
            while stream.read(1 << 20):
                pass
        measurements = {variant: [] for variant in variants}
        for round_index in range(ROUNDS):
            start = round_index % len(variants)
            for position, (solver, workers) in enumerate(variants[start:] + variants[:start], 1):
                with tempfile.TemporaryDirectory(dir=directory) as work:
                    job = configure(args, Path(work), input_file, solver, workers, profile=profile, timed=True)
                    before = os.getloadavg()[0]
                    started = time.perf_counter_ns()
                    run = execute(["/usr/bin/time", "-lp", *job.command], ENV)
                    wall = (time.perf_counter_ns() - started) / 1e9
                    after = os.getloadavg()[0]
                    _, user, system, rss = REFERENCE["timing"](run.stderr)
                    observed = statistics_for(job, solver)
                    require(observed == reference[solver], f"{job.metadata}: timed {solver} statistics differ")
                    phases = (None, None, None)
                    if solver == "tin":
                        match = TIN_TIMINGS.search(run.stderr)
                        require(match, f"Missing Java TIN phase timings:\n{run.stderr}")
                        phases = tuple(int(value) / 1e9 for value in match.groups())
                        data = json.loads(job.metadata.read_text())
                        require((data["pointsRead"], data["pointsSelected"], data["pointsWritten"])
                                == (input_count, selected, 0) and data["hagTin"] == result["support"]["tin"],
                                f"{job.metadata}: timed HAG TIN metadata differ")
                    writer.writerow((profile.name, source_type, round_index + 1, position, solver, workers, input_count,
                                     selected, f"{wall:.9f}", user, system, rss, *phases, before, after))
                    measurements[solver, workers].append((wall, user + system, rss))
                    print(f"{profile.name} {source_type} {round_index + 1}/{ROUNDS} {solver}-{workers}: {wall:.3f} s, "
                          f"1m load {before:.2f} → {after:.2f}", flush=True)
        for (solver, workers), samples in measurements.items():
            walls, cpu, peak = zip(*samples)
            print(f"{profile.name} {source_type} {solver}-{workers}: median {statistics.median(walls):.3f} s "
                  f"({min(walls):.3f}–{max(walls):.3f}), median CPU {statistics.median(cpu):.3f} s, "
                  f"max RSS {max(peak) / (1 << 20):.1f} MiB", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pdal", type=Path, help="path to PDAL 2.10.2")
    parser.add_argument("--gdal", type=Path, help="GDAL tool directory, default alongside PDAL")
    parser.add_argument("--cli", type=Path, default=Path("build/install/pointcloud/bin/pointcloud"))
    parser.add_argument("--data", type=Path, default=Path(".cache/test-data"))
    parser.add_argument("--work", type=Path, default=Path(".cache/hag-tin"))
    parser.add_argument("--benchmark-csv", type=Path, help="save 40 LAZ and 20 prepared LAS timed runs")
    args = parser.parse_args()
    args.pdal, args.cli, args.data, args.work = (value.resolve() for value in (args.pdal, args.cli, args.data, args.work))
    args.gdal = args.gdal.resolve() if args.gdal is not None else args.pdal.parent
    version = execute([str(args.pdal), "--version"], ENV).stdout
    require(re.search(r"^pdal 2\.10\.2(?:\s|$)", version, re.MULTILINE), f"Expected PDAL 2.10.2:\n{version}")
    require(not args.benchmark_csv or platform.system() == "Darwin", "Timing requires macOS /usr/bin/time -lp")
    args.work.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="run-", dir=args.work))
    print(f"HAG TIN artifacts: {work}", flush=True)
    plane(args, work / "plane")
    results = []
    for profile in PROFILES:
        source = args.data / profile.laz
        REFERENCE["inspect_input"](source, profile.size, profile.points, 3, RECORD_SIZE)
        results.append((profile, source, *acceptance(args, work / profile.name, source, profile)))
    if args.benchmark_csv:
        print(f"Starting timings on {platform.platform()}, {os.cpu_count()} logical CPUs, load {os.getloadavg()}", flush=True)
        args.benchmark_csv.parent.mkdir(parents=True, exist_ok=True)
        with args.benchmark_csv.open("w", newline="", buffering=1) as stream:
            writer = csv.writer(stream, lineterminator="\n")
            writer.writerow(("profile", "input", "round", "position", "solver", "reader_workers", "points_read",
                             "core_vegetation", "wall_s", "user_s", "system_s", "peak_rss_bytes", "ground_s", "tin_s",
                             "query_s", "loadavg_1m_before", "loadavg_1m_after"))
            for item in results:
                benchmark(args, writer, work, *item)


if __name__ == "__main__":
    main()
