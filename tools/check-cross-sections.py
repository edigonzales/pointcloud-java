"""Verify cross sections with an exact LAS-record oracle and PDAL 2.10.2."""

from __future__ import annotations

import argparse
from collections import Counter
import csv
import filecmp
from itertools import zip_longest
import json
import math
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


COPC = runpy.run_path(str(Path(__file__).with_name("check-copc.py")))
REFERENCE = COPC["REFERENCE"]
execute = COPC["execute"]
require = COPC["require"]
read_header = COPC["read_las_header"]
ENV = dict(os.environ, JAVA_OPTS="-Xmx512m", LC_ALL="C")
ENV.setdefault("ARBITER_CA_INFO", "/etc/ssl/cert.pem")
ROUNDS = 5
WIDTH = 4
CSV_FIELDS = ("station", "offset", "x", "y", "z", "classification", "intensity",
              "return_number", "number_of_returns")


class Profile(NamedTuple):
    name: str
    filename: str
    size: int
    source_count: int
    point_format: int
    record_length: int
    start: tuple
    end: tuple
    bounds: str
    selected: int
    expression: str | None = None
    url: str | None = None


PROFILES = (
    Profile("riedholz", "so-2019-riedholz.laz", 30_303_122, 7_327_607, 3, 34, (2610250, 1232695),
            (2610260, 1232565), "([2610248,2610262],[1232564.84,1232695.16])",
            12_261, "Withheld == 0 && Classification >= 2 && Classification <= 5"),
    Profile("stgallen", "swisssurface3d_2024_2745-1254_2056_5728.copc.laz",
            175_785_972, 29_053_851, 6, 30, (2745430, 1254440), (2745570, 1254550),
            "([2745428.76,2745571.24],[1254438.42,1254551.58])", 26_942, url=COPC["STGALLEN_URL"]),
)


class Job(NamedTuple):
    output: Path
    metadata: Path
    command: list


class Accepted(NamedTuple):
    envelope: Path
    records: list
    raw_multiset: Counter


def section_polygon(profile):
    (ax, ay), (bx, by) = profile.start, profile.end
    dx, dy = bx - ax, by - ay
    half = WIDTH / 2
    nx, ny = -half * dy / math.hypot(dx, dy), half * dx / math.hypot(dx, dy)
    ring = [(ax + nx, ay + ny), (ax - nx, ay - ny), (bx - nx, by - ny), (bx + nx, by + ny)]
    vertices = ", ".join(f"{x!r} {y!r}" for x, y in [*ring, ring[0]])
    return f"POLYGON (({vertices}))"


def configure(args, directory, profile, engine, workers, *, output="las", envelope=None, https=False):
    directory.mkdir(parents=True, exist_ok=True)
    is_pdal = engine == "pdal"
    use_copc = profile.url is not None and engine != "box" and envelope is None
    source = profile.url if https else envelope or args.data / profile.filename
    reader = {"type": "readers.copc" if use_copc else "readers.las", "filename": str(source)}
    if use_copc:
        reader["bounds"] = profile.bounds
    if is_pdal:
        reader["requests" if use_copc else "threads"] = workers
    stages = [reader]
    if envelope is None and profile.expression:
        stages.append({"type": "filters.expression", "expression": profile.expression})
    if engine == "box":
        stages.append({"type": "filters.crop", "bounds": profile.bounds})
    elif engine in ("java-polygon", "pdal"):
        stages.append({"type": "filters.crop", "polygon": section_polygon(profile)})
    else:
        stages.append({"type": "filters.cross_section", "start": profile.start, "end": profile.end, "width": WIDTH})

    config = directory / "pipeline.json"
    metadata = directory / "metadata.json"
    target = directory / f"output.{output}"
    if output == "null":
        stages.extend(({"type": "filters.stats", "dimensions": "X"}, {"type": "writers.null"}))
    elif output == "csv":
        if profile.name == "riedholz":
            stages.append({"type": "filters.hag_dem", "raster": str(args.dem), "zero_ground": False})
        stages.append({"type": "writers.profile", "filename": str(target)})
    else:
        writer = {"type": "writers.las", "filename": str(target), "compression": False,
                  "forward": "all", "extra_dims": "all"}
        if is_pdal:
            writer.update(minor_version=4 if profile.point_format >= 6 else 2, dataformat_id=profile.point_format)
        stages.append(writer)
    config.write_text(json.dumps({"pipeline": stages}, indent=2) + "\n")
    command = ([args.pdal, "pipeline", config, "--stream"] if is_pdal else
               [args.cli, "--diagnostics", "pipeline", config, "--laz-workers", workers])
    return Job(target, metadata, list(map(str, [*command, "--metadata", metadata])))


def las_records(path, profile):
    with path.open("rb") as stream:
        header = read_header(stream)
        offset = struct.unpack_from("<I", header, 96)[0]
        length = struct.unpack_from("<H", header, 105)[0]
        modern = profile.point_format >= 6
        count = struct.unpack_from("<Q" if modern else "<I", header, 247 if modern else 107)[0]
        evlr_offset, evlr_count = struct.unpack_from("<QI", header, 235) if modern else (0, 0)
        data_end = offset + count * length
        require(header[24:26] == (b"\x01\x04" if modern else b"\x01\x02")
                and header[104] == profile.point_format and length == profile.record_length
                and len(header) <= offset <= data_end <= path.stat().st_size
                and (evlr_offset == data_end if evlr_count else not evlr_offset and data_end == path.stat().st_size),
                f"{path}: unexpected uncompressed LAS layout")
        require(struct.unpack_from("<6d", header, 131) == (.01, .01, .01, 0, 0, 0),
                f"{path}: expected original centimetre quantization and offsets")
        stream.seek(offset)
        for start in range(0, count, 8192):
            size = min(8192, count - start) * length
            block = stream.read(size)
            require(len(block) == size, f"{path}: truncated point data")
            yield from (block[i:i + length] for i in range(0, size, length))


def exact_section(records, profile):
    # The two pinned sources use raw integer centimetres. Squaring the cross product
    # lets the oracle compare to the true closed side boundaries using only integers.
    (ax, ay), (bx, by) = profile.start, profile.end
    dx, dy = 100 * (bx - ax), 100 * (by - ay)
    length_squared = dx * dx + dy * dy
    side_squared = (50 * WIDTH) ** 2 * length_squared
    for raw in records:
        x, y = struct.unpack_from("<ii", raw)
        x, y = x - 100 * ax, y - 100 * ay
        dot, cross = x * dx + y * dy, y * dx - x * dy
        if 0 <= dot <= length_squared and cross * cross <= side_squared:
            yield raw


def verify_las(job, profile, expected, multiset, engine):
    actual = las_records(job.output, profile)
    if engine == "pdal":
        require(Counter(actual) == multiset, f"{job.output}: PDAL raw record multiset differs")
    else:
        for ordinal, (raw, reference) in enumerate(zip_longest(actual, expected)):
            require(raw == reference, f"{job.output}: source raw record/order differs at {ordinal}")


def verify_csv(job, profile, records):
    (ax, ay), (bx, by) = profile.start, profile.end
    dx, dy = bx - ax, by - ay
    length = math.hypot(dx, dy)
    legacy = profile.point_format < 6
    hag = profile.name == "riedholz"
    int_fields = CSV_FIELDS[5:]
    max_station = max_offset = 0.
    with job.output.open(newline="", encoding="utf-8") as stream:
        rows = csv.DictReader(stream)
        expected_fields = CSV_FIELDS + (("height_above_ground",) if hag else ())
        require(tuple(rows.fieldnames or ()) == expected_fields, f"{job.output}: unexpected profile header")
        for ordinal, (row, raw) in enumerate(zip_longest(rows, records)):
            require(row is not None and raw is not None and None not in row, f"{job.output}: row count or width differs")
            rx, ry, rz, intensity = struct.unpack_from("<iiiH", raw)
            x, y = (rx - 100 * ax) / 100, (ry - 100 * ay) / 100
            station = (dx * x + dy * y) / length
            offset = (dx * y - dy * x) / length
            returns = raw[14]
            return_width = 3 if legacy else 4
            return_mask = (1 << return_width) - 1
            classification = raw[15] & 31 if legacy else raw[16]
            values = (classification, intensity, returns & return_mask, (returns >> return_width) & return_mask)
            require(tuple(int(row[field]) for field in int_fields) == values,
                    f"{job.output}: measurement attributes differ at row {ordinal}")
            require(tuple(float(row[field]) for field in ("x", "y", "z")) == tuple(v * .01 for v in (rx, ry, rz)),
                    f"{job.output}: original XYZ differ at row {ordinal}")
            actual_station, actual_offset = float(row["station"]), float(row["offset"])
            require(math.isfinite(actual_station) and math.isfinite(actual_offset),
                    f"{job.output}: nonfinite station or offset at row {ordinal}")
            max_station = max(max_station, abs(actual_station - station))
            max_offset = max(max_offset, abs(actual_offset - offset))
            if hag:
                require(math.isfinite(float(row["height_above_ground"])),
                        f"{job.output}: expected a finite DEM height at row {ordinal}")
    require(max_station <= 1e-9 and max_offset <= 1e-9, f"{job.output}: station or offset differs")
    print(f"{profile.name} CSV: station/offset maximum error {max_station:.3g}/{max_offset:.3g}", flush=True)


def verify_counts(job, profile, engine, output):
    data = json.loads(job.metadata.read_text())
    if engine != "pdal":
        expected_written = 0 if output == "null" else profile.selected
        require((data["pointsSelected"], data["pointsWritten"]) == (profile.selected, expected_written),
                f"{job.metadata}: selected or written point count differs")
    if output == "null":
        stat = (data["stages"]["filters.stats"]["statistic"][0] if engine == "pdal"
                else data["statistics"][0]["dimensions"][0])
        require(stat["name"] == "X" and stat["count"] == profile.selected,
                f"{job.metadata}: unexpected statistics point count")


def same_java(job, baseline):
    require(filecmp.cmp(job.output, baseline.output, shallow=False), f"{job.output}: outputs are not byte-identical")
    require(job.metadata.read_bytes() == baseline.metadata.read_bytes(), f"{job.metadata}: JSON metadata differs")


def verify_copc_diagnostics(profile, result, https=False):
    match = COPC["COPC_DIAGNOSTICS"].search(result.stderr)
    require(match, f"Missing COPC candidate diagnostics:\n{result.stderr}")
    chunks, points, compressed = map(int, match.groups())
    require(0 < chunks and profile.selected < points < profile.source_count and 0 < compressed < profile.size,
            f"{profile.name}: COPC candidate pruning missing")
    if not https:
        return chunks, points, compressed
    match = COPC["HTTP_DIAGNOSTICS"].search(result.stderr)
    require(match, f"Missing COPC HTTP diagnostics:\n{result.stderr}")
    reads = COPC["HttpReads"](*map(int, match.groups()))
    require(reads.point_requests > reads.point_retries and reads.metadata_requests > 0
            and reads.requests == reads.metadata_requests + reads.point_requests
            and (reads.point_bytes >= compressed if reads.point_retries else reads.point_bytes == compressed),
            f"{profile.name}: HTTP transfer does not match COPC candidates: {reads}")
    return reads


def acceptance(args, work, profile):
    reference = configure(args, work / "envelope", profile, "box", 1)
    execute(reference.command, ENV)
    envelope = list(las_records(reference.output, profile))
    expected = list(exact_section(envelope, profile))
    require(len(expected) == profile.selected, f"{profile.name}: exact oracle found {len(expected)} records")
    multiset = Counter(expected)
    source = args.data / profile.filename
    source_srs = COPC["spatial_reference"](args.pdal, source, (2056,))
    source_vlrs = [record for record in REFERENCE["projection_and_other_vlrs"](source) if record[0] != b"copc"]
    baselines = {}
    print(f"{profile.name}: exact oracle selected {profile.selected:,} from {len(envelope):,} envelope records",
          flush=True)
    for output in ("las", "csv"):
        engines = ("java", "pdal") if output == "las" else ("java",)
        for engine in engines:
            for workers in (1, 4):
                for https in (False, True) if args.https and profile.url else (False,):
                    job = configure(args, work / f"{output}-{engine}-{workers}-{'https' if https else 'file'}",
                                    profile, engine, workers, output=output, https=https)
                    result = execute(job.command, ENV, args.remote_timeout if https else None)
                    verify_counts(job, profile, engine, output)
                    if output == "las":
                        verify_las(job, profile, expected, multiset, engine)
                        srs = COPC["spatial_reference"](args.pdal, job.output, (2056,))
                        require(srs == source_srs, f"{job.output}: CRS differs from source")
                    if engine == "java":
                        same_java(job, baselines.setdefault(output, job))
                        if output == "las":
                            require(REFERENCE["projection_and_other_vlrs"](job.output) == source_vlrs,
                                    f"{job.output}: transferable VLRs differ from source")
                        if profile.url:
                            print(f"{profile.name} {output} {'HTTPS' if https else 'local'} Java {workers}: "
                                  f"{verify_copc_diagnostics(profile, result, https)}", flush=True)
    verify_csv(baselines["csv"], profile, expected)
    print(f"{profile.name}: Java LAS and CSV worker/transport parity, raw order and PDAL multiset/CRS verified",
          flush=True)
    return Accepted(reference.output, expected, multiset)


def benchmark(args, work, accepted):
    target = args.benchmark_csv
    target.parent.mkdir(parents=True, exist_ok=True)
    variants = tuple((name, workers) for workers in (1, 4) for name in ("java", "pdal"))
    controls = (("java", 1), ("java-polygon", 1), ("pdal", 1))
    riedholz = PROFILES[0]
    control = accepted[riedholz.name]
    for engine, workers in controls:
        job = configure(args, work / f"control-{engine}", riedholz, engine, workers, envelope=control.envelope)
        execute(job.command, ENV)
        verify_las(job, riedholz, control.records, control.raw_multiset, engine)

    print(f"Starting timings on {platform.platform()}, {os.cpu_count()} logical CPUs, load {os.getloadavg()}",
          flush=True)
    profiles = [(profile, variants, None, "las") for profile in PROFILES]
    profiles.append((riedholz, controls, control.envelope, "null"))
    with target.open("w", newline="", buffering=1) as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(("profile", "input", "output", "round", "position", "engine", "reader_workers", "selected",
                         "wall_s", "user_s", "system_s", "peak_rss_bytes", "loadavg_1m_before", "loadavg_1m_after"))
        for profile, variants, envelope, output in profiles:
            source = envelope or args.data / profile.filename
            with source.open("rb") as cached:
                while cached.read(1 << 20):
                    pass
            expected = accepted[profile.name]
            label = "prepared-las" if envelope else ("copc" if profile.url else "laz")
            samples = {variant: [] for variant in variants}
            for index in range(ROUNDS):
                start = index % len(variants)
                for position, (engine, workers) in enumerate(variants[start:] + variants[:start], 1):
                    with tempfile.TemporaryDirectory(dir=work) as scratch:
                        job = configure(args, Path(scratch), profile, engine, workers, output=output, envelope=envelope)
                        before = os.getloadavg()[0]
                        started = time.perf_counter_ns()
                        result = execute(["/usr/bin/time", "-lp", *job.command], ENV)
                        wall = (time.perf_counter_ns() - started) / 1e9
                        after = os.getloadavg()[0]
                        _, user, system, rss = COPC["timing"](result.stderr)
                        verify_counts(job, profile, engine, output)
                        if output == "las":
                            verify_las(job, profile, expected.records, expected.raw_multiset, engine)
                        samples[engine, workers].append((wall, user + system, rss))
                        writer.writerow((profile.name, label, output, index + 1, position, engine, workers,
                                         profile.selected, f"{wall:.9f}", user, system, rss,
                                         f"{before:.3f}", f"{after:.3f}"))
                        print(f"{profile.name} {label} {index + 1}/{ROUNDS} {engine}-{workers}: {wall:.3f} s, "
                              f"load {before:.2f} → {after:.2f}", flush=True)
            for (engine, workers), measurements in samples.items():
                walls, cpu, peak = zip(*measurements)
                print(f"{profile.name} {label} {engine}-{workers}: median {statistics.median(walls):.3f} s "
                      f"({min(walls):.3f}–{max(walls):.3f}), median CPU {statistics.median(cpu):.3f} s, "
                      f"max RSS {max(peak) / (1 << 20):.1f} MiB", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pdal", type=Path, help="path to PDAL 2.10.2")
    parser.add_argument("--cli", type=Path, default=Path("build/install/pointcloud/bin/pointcloud"))
    parser.add_argument("--data", type=Path, default=Path(".cache/test-data"))
    parser.add_argument("--dem", type=Path, default=Path(".cache/height-thresholds/dem/riedholz.tif"))
    parser.add_argument("--work", type=Path, default=Path(".cache/cross-sections"))
    parser.add_argument("--https", action="store_true", help="also verify the public St. Gallen HTTPS source")
    parser.add_argument("--remote-timeout", type=int, default=120, metavar="SECONDS")
    parser.add_argument("--benchmark-csv", type=Path, help="also run and record 55 local timing trials")
    args = parser.parse_args()
    if args.benchmark_csv and platform.system() != "Darwin":
        parser.error("timing requires macOS /usr/bin/time -lp")
    if args.remote_timeout < 1:
        parser.error("--remote-timeout must be positive")
    args.pdal, args.cli, args.data, args.dem, args.work = (
        path.resolve() for path in (args.pdal, args.cli, args.data, args.dem, args.work)
    )
    require(args.dem.is_file(), f"Missing fixture {args.dem}. Prepare the Riedholz DEM with tools/check-height-thresholds.py.")
    version = execute([str(args.pdal), "--version"], ENV).stdout
    require(re.search(r"^pdal 2\.10\.2(?:\s|$)", version, re.MULTILINE), f"Expected PDAL 2.10.2:\n{version}")
    for profile in PROFILES:
        REFERENCE["inspect_input"](args.data / profile.filename, profile.size, profile.source_count,
                                   profile.point_format, profile.record_length)
    args.work.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="run-", dir=args.work))
    print(f"Cross-section artifacts: {work}", flush=True)
    remote = PROFILES[-1]
    endpoint = COPC["Profile"](remote.name, args.data / remote.filename, remote.size, remote.source_count,
                               remote.point_format, remote.record_length, remote.bounds, remote.selected, (2056,),
                               (), remote.url, 0)
    preflight = COPC["https_preflight"]
    etag = preflight(endpoint, args.remote_timeout) if args.https else None
    accepted = {profile.name: acceptance(args, work / profile.name, profile) for profile in PROFILES}
    if args.https:
        require(preflight(endpoint, args.remote_timeout) == etag, f"{remote.url}: ETag changed during verification")
    if args.benchmark_csv:
        benchmark(args, work, accepted)


if __name__ == "__main__":
    main()
