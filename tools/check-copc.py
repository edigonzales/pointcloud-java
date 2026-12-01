"""Verify COPC bounds against whole-file crop and PDAL 2.10.2, optionally over HTTPS."""

import argparse
from collections import Counter
from contextlib import closing, suppress
import csv
import filecmp
import http.client
import json
import os
from pathlib import Path
import platform
import re
import runpy
import shlex
import signal
import statistics
import struct
import subprocess
import tempfile
import time
from typing import NamedTuple
from urllib.parse import urlsplit


REFERENCE = runpy.run_path(str(Path(__file__).with_name("check-parallel-data.py")))
require = REFERENCE["require"]
timing = REFERENCE["timing"]
read_las_header = REFERENCE["read_las_header"]
ENV = dict(os.environ, JAVA_OPTS="-Xmx512m", LC_ALL="C")
VARIANTS = tuple((engine, workers) for workers in (1, 4)
                 for engine in ("java-full", "java-copc", "pdal-copc"))
HTTPS_VARIANTS = tuple(variant for variant in VARIANTS if variant[0] != "java-full")
BASELINE_VARIANTS = (("java-baseline", 1), ("java-baseline", 4))
ROUNDS = 5
WARM_BLOCK = 1 << 20
COPC_DIAGNOSTICS = re.compile(r"^COPC bounds: chunks=(\d+) points=(\d+) bytes=(\d+)$", re.MULTILINE)
HTTP_DIAGNOSTICS = re.compile(
    r"^COPC HTTP: requests=(\d+) metadataRequests=(\d+) pointRequests=(\d+)"
    r" metadataBytes=(\d+) pointBytes=(\d+) retries=(\d+) pointRetries=(\d+)$",
    re.MULTILINE,
)
AUTZEN_URL = "https://s3.amazonaws.com/hobu-lidar/autzen-classified.copc.laz"
STGALLEN_URL = (
    "https://data.geo.admin.ch/ch.swisstopo.swisssurface3d/swisssurface3d_2024_2745-1254/"
    "swisssurface3d_2024_2745-1254_2056_5728.copc.laz"
)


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
    url: str
    point_requests: int


class Run(NamedTuple):
    output: Path
    metadata: Path
    command: tuple


class Accepted(NamedTuple):
    output: Path
    copc_metadata: bytes
    srs: dict


class HttpReads(NamedTuple):
    requests: int
    metadata_requests: int
    point_requests: int
    metadata_bytes: int
    point_bytes: int
    retries: int
    point_retries: int


def execute(command, env, timeout=None):
    if timeout is None:
        return REFERENCE["execute"](command, env)
    # /usr/bin/time launches a child. Terminate the group when deadline or interrupt cancels a run.
    with subprocess.Popen(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                          start_new_session=os.name == "posix") as process:
        try:
            stdout, stderr = process.communicate(timeout=timeout)
        except BaseException:
            with suppress(ProcessLookupError):
                if os.name == "posix":
                    os.killpg(process.pid, signal.SIGKILL)
                else:
                    process.kill()
            process.communicate()
            raise
    require(process.returncode == 0, f"Exit {process.returncode}: {shlex.join(command)}\n{stdout}{stderr}")
    return subprocess.CompletedProcess(command, process.returncode, stdout, stderr)


def prepare_run(args, directory, profile, engine, workers, https=False):
    directory.mkdir(parents=True, exist_ok=True)
    output, metadata, config = (directory / name for name in ("output.las", "metadata.json", "pipeline.json"))
    source = profile.url if https else str(profile.source)
    reader = {"type": "readers.copc", "filename": source, "bounds": profile.bounds}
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
        cli = args.baseline_cli if engine == "java-baseline" else args.cli
        command = [cli, "--diagnostics", "pipeline", config, "--laz-workers", workers, "--metadata", metadata]
    config.write_text(json.dumps({"pipeline": [*stages, writer]}, indent=2) + "\n")
    return Run(output, metadata, tuple(map(str, command)))


def verify_output(profile, engine, run, quantization, stderr, https=False):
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
    if engine not in ("java-copc", "java-baseline"):
        return None, None
    candidates = COPC_DIAGNOSTICS.findall(stderr)
    require(len(candidates) == 1, f"Expected one COPC index diagnostic:\n{stderr}")
    candidates = tuple(map(int, candidates[0]))
    require(candidates == profile.candidates,
            f"{profile.name}: expected COPC chunks, points, bytes {profile.candidates}, actual {candidates}")
    if not https:
        return candidates, None
    matches = HTTP_DIAGNOSTICS.findall(stderr)
    require(len(matches) == 1, f"Expected one COPC HTTP transfer diagnostic:\n{stderr}")
    reads = HttpReads(*map(int, matches[0]))
    require(reads.requests == reads.metadata_requests + reads.point_requests and reads.metadata_requests > 0
            and reads.metadata_bytes >= 589 and reads.point_retries <= reads.retries <= reads.requests,
            f"{profile.name}: inconsistent HTTP counts: {reads}")
    require(reads.point_requests - reads.point_retries == profile.point_requests,
            f"{profile.name}: expected {profile.point_requests} point GETs plus retries, got {reads}")
    expected_bytes = profile.candidates[2]
    require(reads.point_bytes >= expected_bytes if reads.point_retries else reads.point_bytes == expected_bytes,
            f"{profile.name}: expected {expected_bytes} point bytes plus any retries, got {reads}")
    return candidates, reads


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


def https_preflight(profile, timeout):
    uri = urlsplit(profile.url)
    with closing(http.client.HTTPSConnection(uri.hostname, timeout=timeout)) as connection:
        connection.request("GET", uri.path, headers={"Range": "bytes=0-588", "Accept-Encoding": "identity"})
        with connection.getresponse() as response:
            require(response.status == 206 and response.getheader("Content-Range") == f"bytes 0-588/{profile.size}",
                    f"{profile.url}: expected a 589-byte range from the pinned {profile.size}-byte object")
            etag = response.getheader("ETag", "")
            require(re.fullmatch(r'"[\x21\x23-\x7e\x80-\xff]*"', etag)
                    and response.getheader("Content-Encoding", "identity").lower() == "identity",
                    f"{profile.url}: expected a strong ETag and identity encoding")
            with profile.source.open("rb") as local:
                require(response.read(589) == local.read(589),
                        f"{profile.url}: LAS/COPC prefix differs from the local fixture")
    return etag


def acceptance(args, work, profile, quantization):
    source_srs = spatial_reference(args.pdal, profile.source, profile.crs)
    baseline = None
    reference_points = None
    metadata_by_engine = {}
    for engine, workers in VARIANTS:
        run = prepare_run(args, work / f"{engine}-{workers}", profile, engine, workers)
        result = execute(run.command, ENV)
        candidates, _ = verify_output(profile, engine, run, quantization, result.stderr)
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
    return Accepted(baseline, metadata_by_engine["java-copc"], source_srs)


def verify_against_baseline(profile, engine, run, quantization, stderr, baseline, reference_points, https):
    candidates, reads = verify_output(profile, engine, run, quantization, stderr, https)
    require_same_output(profile, engine, run, baseline.output, reference_points)
    if engine in ("java-copc", "java-baseline"):
        require(run.metadata.read_bytes() == baseline.copc_metadata,
                f"{run.metadata}: Java JSON metadata differs from local COPC")
    return candidates, reads


def accept_https(args, work, profile, quantization, baseline):
    reference_points = Counter(records(baseline.output, profile))
    for engine, workers in HTTPS_VARIANTS:
        run = prepare_run(args, work / f"{engine}-{workers}", profile, engine, workers, https=True)
        result = execute(run.command, ENV, args.remote_timeout)
        _, reads = verify_against_baseline(profile, engine, run, quantization, result.stderr,
                                          baseline, reference_points, https=True)
        require(spatial_reference(args.pdal, run.output, profile.crs) == baseline.srs,
                f"{run.output}: CRS differs from local source")
        if reads:
            print(f"{profile.name} Java HTTPS {workers}: {reads}", flush=True)
        print(f"{profile.name} HTTPS {engine}-{workers}: {profile.selected:,} raw records and CRS verified",
              flush=True)


def benchmark(args, work, profiles, accepted, quantizations, https=False):
    transport = "https" if https else "file"
    target = args.https_benchmark_csv if https else args.benchmark_csv
    variants = HTTPS_VARIANTS if https else VARIANTS
    if not https and args.baseline_cli:
        variants = tuple(variant for variant in VARIANTS if variant[0] == "java-copc") + BASELINE_VARIANTS
    target.parent.mkdir(parents=True, exist_ok=True)
    print(f"Starting {transport} timings on {platform.platform()}, {os.cpu_count()} logical CPUs, load {os.getloadavg()}",
          flush=True)
    with target.open("w", newline="") as stream:
        writer = csv.writer(stream, lineterminator="\n")
        writer.writerow(("profile", "round", "position", "engine", "reader_workers", "source_points",
                         "points_written", "wall_s", "user_s", "system_s", "peak_rss_bytes", "candidate_chunks",
                         "candidate_points", "candidate_compressed_bytes", "loadavg_1m_before", "loadavg_1m_after",
                         "transport", *(f"http_{field}" for field in HttpReads._fields)))
        for profile in profiles:
            baseline = accepted[profile.name]
            reference_points = Counter(records(baseline.output, profile))
            if not https:
                with profile.source.open("rb") as source:
                    while source.read(WARM_BLOCK):
                        pass
            samples = {variant: [] for variant in variants}
            for index in range(ROUNDS):
                start = index % len(variants)
                order = variants[start:] + variants[:start]
                for position, (engine, workers) in enumerate(order, 1):
                    with tempfile.TemporaryDirectory(dir=work) as scratch:
                        run = prepare_run(args, Path(scratch), profile, engine, workers, https)
                        before = os.getloadavg()[0]
                        started = time.perf_counter_ns()
                        result = execute(["/usr/bin/time", "-lp", *run.command], ENV,
                                         args.remote_timeout if https else None)
                        wall = (time.perf_counter_ns() - started) / 1e9
                        after = os.getloadavg()[0]
                        _, user, system, rss = timing(result.stderr)
                        candidates, reads = verify_against_baseline(
                            profile, engine, run, quantizations[profile.source], result.stderr,
                            baseline, reference_points, https)
                        writer.writerow((profile.name, index + 1, position, engine, workers, profile.points,
                                         profile.selected, f"{wall:.9f}", user, system, rss,
                                         *(candidates or (None, None, None)), f"{before:.3f}", f"{after:.3f}",
                                         transport, *(reads or (None,) * len(HttpReads._fields))))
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
    parser.add_argument("--baseline-cli", type=Path,
                        help="compare the installed Java CLIs on the three local COPC windows in --benchmark-csv")
    parser.add_argument("--https", action="store_true", help="verify the same three windows over public HTTPS")
    parser.add_argument("--https-benchmark-csv", type=Path,
                        help="verify HTTPS and record 60 WAN trials on the three windows (about 1 GB)")
    parser.add_argument("--remote-timeout", type=int, default=120, metavar="SECONDS",
                        help="deadline per HTTPS Java or PDAL run (default: %(default)s)")
    args = parser.parse_args()
    if args.baseline_cli and not args.benchmark_csv:
        parser.error("--baseline-cli requires --benchmark-csv")
    if args.remote_timeout < 1:
        parser.error("--remote-timeout must be positive")
    if (args.benchmark_csv or args.https_benchmark_csv) and platform.system() != "Darwin":
        parser.error("timing requires macOS /usr/bin/time -lp")
    args.pdal, args.cli, args.data, args.work = (path.resolve() for path in (args.pdal, args.cli, args.data, args.work))
    if args.baseline_cli:
        args.baseline_cli = args.baseline_cli.resolve()
    version = execute([str(args.pdal), "--version"], ENV).stdout
    require(re.search(r"^pdal 2\.10\.2(?:\s|$)", version, re.MULTILINE), f"Expected PDAL 2.10.2:\n{version}")

    autzen = Profile("autzen", args.data / "autzen-classified.copc.laz", 81_123_042, 10_653_336, 7, 36,
                     "([636550,636850],[850650,850950])", 67_557, (2992, 6360),
                     (10, 440_021, 3_942_505), AUTZEN_URL, 6)
    stgallen = Profile("stgallen", args.data / "swisssurface3d_2024_2745-1254_2056_5728.copc.laz",
                       175_785_972, 29_053_851, 6, 30, "([2745400,2745600],[1254400,1254600])",
                       1_528_505, (2056,), (174, 3_471_709, 24_156_787), STGALLEN_URL, 25)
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
    if args.https or args.https_benchmark_csv:
        sources = (autzen, stgallen)
        etags = [https_preflight(profile, args.remote_timeout) for profile in sources]
        for profile in profiles:
            accept_https(args, work / "https" / profile.name, profile, quantizations[profile.source],
                         accepted[profile.name])
    if args.benchmark_csv:
        benchmark(args, work, profiles, accepted, quantizations)
    if args.https_benchmark_csv:
        benchmark(args, work, profiles, accepted, quantizations, https=True)
    if args.https or args.https_benchmark_csv:
        for profile, etag in zip(sources, etags):
            require(https_preflight(profile, args.remote_timeout) == etag,
                    f"{profile.url}: ETag changed during HTTPS acceptance")


if __name__ == "__main__":
    main()
