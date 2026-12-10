#!/usr/bin/env python3
"""Collect read-only A800 node observations and report them to the BeModel N-16 API."""

from __future__ import annotations

import argparse
import csv
from dataclasses import dataclass
from datetime import datetime, timezone
import http.client
import json
import logging
import os
from pathlib import Path, PurePosixPath
import re
import ssl
import subprocess
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
import xml.etree.ElementTree as ET

LOG = logging.getLogger("node-observations")
TOKEN_ENV = "COMPUTE_NODE_OBSERVATION_TOKEN"
ENDPOINT = "/api/compute/node-observations"
MAX_LONG = (1 << 63) - 1
GPU_UUID = re.compile(r"GPU-[A-Za-z0-9-]{1,76}")
DOCKER_ID = re.compile(r"[0-9a-f]{64}")
GPU_FIELDS = (
    "uuid", "index", "mig.mode.current", "ecc.mode.current",
    "ecc.errors.uncorrected.volatile.total", "utilization.gpu", "memory.used", "memory.total",
)
GPU_QUERY = ("nvidia-smi", "--query-gpu=" + ",".join(GPU_FIELDS), "--format=csv,noheader,nounits")
GPU_REMAP_QUERY = (
    "nvidia-smi", "--query-remapped-rows=gpu_uuid,remapped_rows.pending,remapped_rows.failure",
    "--format=csv,noheader,nounits",
)
GPU_PROCESSES = ("nvidia-smi", "-q", "-x")
DOCKER_QUERY = (
    "docker", "--host", "unix:///var/run/docker.sock", "container", "ls",
    "--all", "--no-trunc", "--format", "{{.ID}}\t{{.State}}",
)
CONTAINER_STATES = {"created", "running", "paused", "restarting", "removing", "exited", "dead"}
RETRYABLE_HTTP = {408, 429, 500, 502, 503, 504}


class CollectionError(Exception):
    """A structured failure that can be attached to a known resource."""


class UploadError(Exception):
    def __init__(self, reason: str, retryable: bool = False):
        super().__init__(reason)
        self.retryable = retryable


@dataclass(frozen=True)
class Mount:
    path: str
    source: str


@dataclass(frozen=True)
class Config:
    api_url: str
    node_id: int
    node_key: str
    gpus: dict[str, int]
    temporary: Mount
    persistent: Mount
    sources: dict[str, str]
    interval: int
    command_timeout: float
    request_timeout: float
    attempts: int
    test_only: bool


def api_url(value: str) -> str:
    address = urlsplit(value)
    if (address.scheme not in ("https", "http") or not address.hostname
            or address.username is not None or address.password is not None or address.query or address.fragment
            or not address.path.endswith(ENDPOINT)
            or (address.scheme == "http" and address.hostname not in {"127.0.0.1", "::1", "localhost"})):
        raise ValueError("apiUrl must target the node-observations endpoint over HTTPS or loopback HTTP")
    _ = address.port  # Validate an explicit port.
    return value


def load_config(path: Path) -> Config:
    def obj(value: object, label: str, required: set[str], optional: set[str] | None = None) -> dict:
        if not isinstance(value, dict) or not required <= value.keys() or value.keys() - (required | (optional or set())):
            raise ValueError(f"{label} has missing or unsupported fields")
        return value

    def text(value: object, label: str, limit: int) -> str:
        if (not isinstance(value, str) or not value or value != value.strip()
                or len(value.encode("utf-16-le")) > 2 * limit
                or any(ord(ch) < 32 or 127 <= ord(ch) <= 159 for ch in value)):
            raise ValueError(f"invalid {label}")
        return value

    def integer(value: object, label: str, low: int, high: int = MAX_LONG) -> int:
        if type(value) is not int or not low <= value <= high:
            raise ValueError(f"invalid {label}")
        return value

    def timeout(key: str, default: int) -> float:
        raw = data.get(key, default)
        if type(raw) not in (int, float) or not 0 < raw <= 300:
            raise ValueError(f"invalid {key}")
        return float(raw)

    def mount(value: object, name: str) -> Mount:
        entry = obj(value, name, {"path", "source"})
        target = text(entry["path"], f"{name}.path", 4096)
        posix = PurePosixPath(target)
        if not posix.is_absolute() or target.startswith("//") or str(posix) != target or ".." in posix.parts:
            raise ValueError(f"{name}.path must be the absolute mountpoint")
        return Mount(target, text(entry["source"], f"{name}.source", 4096))

    data = obj(
        json.loads(path.read_text(encoding="utf-8-sig")), "configuration",
        {"apiUrl", "nodeId", "nodeKey", "gpus", "mounts", "sources", "intervalSeconds", "evidenceMaxAgeSeconds"},
        {"commandTimeoutSeconds", "requestTimeoutSeconds", "maxAttempts", "testOnly"},
    )
    gpus: dict[str, int] = {}
    if not isinstance(data["gpus"], list) or not data["gpus"]:
        raise ValueError("gpus must contain the registered UUIDs and local indices")
    for entry in data["gpus"]:
        entry = obj(entry, "GPU", {"uuid", "localIndex"})
        uuid = text(entry["uuid"], "GPU UUID", 80)
        index = integer(entry["localIndex"], "localIndex", 0, 32767)
        if not GPU_UUID.fullmatch(uuid) or uuid in gpus or index in gpus.values():
            raise ValueError("invalid or duplicate GPU identity")
        gpus[uuid] = index

    mounts = obj(data["mounts"], "mounts", {"temporary", "persistent"})
    temporary = mount(mounts["temporary"], "mounts.temporary")
    persistent = mount(mounts["persistent"], "mounts.persistent")
    if temporary.path == persistent.path:
        raise ValueError("temporary and persistent mountpoints must differ")
    sources = obj(data["sources"], "sources", {"GPU_OBSERVATION", "NODE_WATERMARK", "RESOURCE_USAGE_LOG"})
    sources = {key: text(source, f"sources.{key}", 128) for key, source in sources.items()}
    if any(source in {"A800_DEMO_FIXTURE", "A800_SIMULATOR_V1"} for source in sources.values()):
        raise ValueError("built-in simulator sources cannot be used for node reports")
    interval = integer(data["intervalSeconds"], "intervalSeconds", 1, 2**31 - 1)
    max_age = integer(data["evidenceMaxAgeSeconds"], "evidenceMaxAgeSeconds", 1, 2**31 - 1)
    if interval >= max_age:
        raise ValueError("intervalSeconds must be shorter than the published evidenceMaxAgeSeconds")
    test_only = data.get("testOnly", False)
    if type(test_only) is not bool:
        raise ValueError("testOnly must be boolean")
    return Config(
        api_url(text(data["apiUrl"], "apiUrl", 2048)), integer(data["nodeId"], "nodeId", 1),
        text(data["nodeKey"], "nodeKey", 64), gpus, temporary, persistent, sources, interval,
        timeout("commandTimeoutSeconds", 8), timeout("requestTimeoutSeconds", 4),
        integer(data.get("maxAttempts", 3), "maxAttempts", 1, 5), test_only,
    )


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="microseconds")


def run_command(command: tuple, timeout: float, error_prefix: str) -> str:
    env = os.environ.copy()
    env.pop(TOKEN_ENV, None)
    env.pop("DOCKER_CONTEXT", None)
    env.pop("DOCKER_HOST", None)
    env["LC_ALL"] = "C"
    try:
        # Only the fixed read-only command lists above are used.
        result = subprocess.run(
            command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            check=True, encoding="utf-8", timeout=timeout, env=env,
        )
    except subprocess.TimeoutExpired:
        raise CollectionError(error_prefix + "_TIMEOUT") from None
    except (subprocess.CalledProcessError, OSError, UnicodeError):
        raise CollectionError(error_prefix + "_FAILED") from None
    return result.stdout


def read_text(path: str) -> str:
    return Path(path).read_text(encoding="utf-8")


def unsigned(text: str, maximum: int) -> int | None:
    if re.fullmatch(r"[0-9]{1,19}", text):
        value = int(text)
        if value <= maximum:
            return value
    return None


def unique_inventory(rows, key) -> dict:
    inventory = {}
    for row in rows:
        identity = key(row)
        # A duplicate identity is ambiguous even if its values happen to match.
        inventory[identity] = None if identity in inventory else row
    return inventory


def gpu_value(row: list[str], remap: list[str] | None, gpu: ET.Element) -> dict:
    _, _, mig, ecc, errors, utilization, used, total = row
    if mig != "Disabled":
        raise CollectionError("GPU_MIG_UNSUPPORTED" if mig == "Enabled" else "GPU_MIG_STATE_UNAVAILABLE")
    if remap is None or len(remap) != 3:
        raise CollectionError("GPU_HEALTH_UNAVAILABLE")
    _, pending, failed = remap
    ecc_errors = unsigned(errors, MAX_LONG)
    if ecc != "Enabled" or pending not in {"Yes", "No"} or failed not in {"Yes", "No"} or ecc_errors is None:
        raise CollectionError("GPU_HEALTH_UNAVAILABLE")
    recovery = gpu.findtext("gpu_recovery_action", default="").strip()
    healthy = pending == "No" and failed == "No" and ecc_errors == 0 and recovery in {"", "N/A", "[N/A]", "None"}

    processes = gpu.find("processes")
    if processes is None:
        raise CollectionError("GPU_OCCUPANCY_UNAVAILABLE")
    process_text = (processes.text or "").strip()
    if process_text not in {"", "None", "No running processes found", "Unidentified processes found"}:
        raise CollectionError("GPU_OCCUPANCY_UNAVAILABLE")
    if any(child.tag != "process_info" for child in processes):
        raise CollectionError("GPU_OCCUPANCY_UNAVAILABLE")

    used_mib = unsigned(used, MAX_LONG >> 20)
    total_mib = unsigned(total, MAX_LONG >> 20)
    # A positive driver-reported VRAM use may reveal occupancy even without visible PIDs.
    occupied = bool(len(processes) or process_text == "Unidentified processes found" or used_mib)
    value = {"healthy": healthy, "occupied": occupied}
    percent = unsigned(utilization, 100)
    if percent is not None:
        value["utilizationPercent"] = percent
    if used_mib is not None and total_mib and used_mib <= total_mib:
        value["vramUsedBytes"] = used_mib << 20
    return value


def gpu_rows(output: str) -> list[list[str]]:
    return [list(map(str.strip, row)) for row in csv.reader(output.splitlines(), strict=True)
            if row and GPU_UUID.fullmatch(row[0].strip())]


def read_gpu_reports(config: Config) -> tuple[dict, dict]:
    try:
        rows = gpu_rows(run_command(GPU_QUERY, config.command_timeout, "GPU_QUERY"))
        remap = gpu_rows(run_command(GPU_REMAP_QUERY, config.command_timeout, "GPU_REMAP_QUERY"))
        xml = ET.fromstring(run_command(GPU_PROCESSES, config.command_timeout, "GPU_PROCESS_QUERY"))
    except (csv.Error, ET.ParseError):
        raise CollectionError("GPU_OUTPUT_INVALID") from None
    if xml.tag != "nvidia_smi_log":
        raise CollectionError("GPU_OUTPUT_INVALID")
    by_uuid = unique_inventory(rows, lambda row: row[0])
    by_index = unique_inventory((row for row in rows if len(row) >= 2), lambda row: unsigned(row[1], 32767))
    remap_by_uuid = unique_inventory(remap, lambda row: row[0])
    processes = unique_inventory(xml.findall("gpu"), lambda gpu: gpu.findtext("uuid", "").strip())
    values, errors = {}, {}
    for uuid, index in config.gpus.items():
        try:
            if uuid not in by_uuid:
                raise CollectionError("GPU_NOT_FOUND")
            row = by_uuid[uuid]
            if row is None or by_index.get(index) is not row:
                raise CollectionError("GPU_IDENTITY_MISMATCH")
            if len(row) != len(GPU_FIELDS):
                raise CollectionError("GPU_OUTPUT_INVALID")
            if processes.get(uuid) is None:
                raise CollectionError("GPU_OCCUPANCY_UNAVAILABLE")
            values[uuid] = gpu_value(row, remap_by_uuid.get(uuid), processes[uuid])
        except CollectionError as error:
            errors[uuid] = str(error)
    return values, errors


def memory_used() -> int:
    try:
        raw = read_text("/proc/meminfo")
    except (OSError, UnicodeError):
        raise CollectionError("MEMINFO_READ_FAILED") from None
    fields = {}
    for line in raw.splitlines():
        match = re.fullmatch(r"(MemTotal|MemAvailable):\s+([0-9]+)\s+kB\s*", line)
        if match:
            key, value = match.groups()
            if key in fields:
                raise CollectionError("MEMINFO_INVALID")
            fields[key] = unsigned(value, MAX_LONG >> 10)
    total, available = fields.get("MemTotal"), fields.get("MemAvailable")
    if not total or available is None or available > total:
        raise CollectionError("MEMINFO_INVALID")
    return (total - available) << 10


def unescape_mount(value: str) -> str:
    return re.sub(r"\\([0-7]{3})", lambda m: chr(int(m[1], 8)), value)


def disk_used(mount: Mount) -> int:
    try:
        fd = os.open(mount.path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            fd_info = read_text(f"/proc/self/fdinfo/{fd}")
            match = re.search(r"^mnt_id:\s*([0-9]+)$", fd_info, re.MULTILINE)
            if not match:
                raise CollectionError("MOUNT_ID_UNAVAILABLE")
            mount_id = match.group(1)
            for line in read_text("/proc/self/mountinfo").splitlines():
                before, separator, after = line.partition(" - ")
                fields, tail = before.split(), after.split()
                if (separator and len(fields) >= 5 and len(tail) >= 2 and fields[0] == mount_id
                        and unescape_mount(fields[4]) == mount.path and unescape_mount(tail[1]) == mount.source):
                    stats = os.fstatvfs(fd)
                    used = (stats.f_blocks - stats.f_bfree) * stats.f_frsize
                    if stats.f_frsize <= 0 or not 0 <= stats.f_bfree <= stats.f_blocks or used > MAX_LONG:
                        raise CollectionError("DISK_USAGE_INVALID")
                    return used
            raise CollectionError("MOUNT_MISMATCH")
        finally:
            os.close(fd)
    except FileNotFoundError:
        raise CollectionError("MOUNT_NOT_FOUND") from None
    except (OSError, UnicodeError):
        raise CollectionError("DISK_READ_FAILED") from None


def container_states(config: Config) -> dict[str, str]:
    output = run_command(DOCKER_QUERY, config.command_timeout, "DOCKER_LIST")
    states = {}
    for line in output.splitlines():
        if not line.strip():
            continue
        container, _, state = line.strip().partition("\t")
        if not DOCKER_ID.fullmatch(container):
            raise CollectionError("DOCKER_OUTPUT_INVALID")
        states[container] = "" if container in states else state
    return states


def make_report(config: Config, event: str, resource: str, timestamp: str, value: dict | None,
                *, error: str | None = None, local_index: int | None = None) -> dict:
    asset = {"GPU": "GPU_OBSERVATION", "CONTAINER": "RESOURCE_USAGE_LOG"}.get(event, "NODE_WATERMARK")
    report = {
        "subjectId": config.node_id, "resourceId": resource, "eventType": event,
        "timestamp": timestamp, "value": value, "source": config.sources[asset], "testOnly": config.test_only,
    }
    if local_index is not None:
        report["localIndex"] = local_index
    if error:
        report.update(status="ERROR", errorCode=error)
        LOG.warning("COLLECTION_FAILED event=%s resource=%s reason=%s", event, resource, error)
    return report


def collect_round(config: Config, known_containers: set[str]) -> tuple[list[dict], bool]:
    heartbeat = make_report(config, "HEARTBEAT", config.node_key, utc_now(), {"alive": True})
    reports = [heartbeat]
    gpu_time = utc_now()
    try:
        gpu_values, gpu_errors = read_gpu_reports(config)
    except CollectionError as error:
        gpu_values = {}
        gpu_errors = dict.fromkeys(config.gpus, str(error))
    for uuid, index in config.gpus.items():
        reports.append(make_report(config, "GPU", uuid, gpu_time, gpu_values.get(uuid),
                                   error=gpu_errors.get(uuid), local_index=index))

    water_time = utc_now()
    watermark = None
    water_error = None
    try:
        memory = memory_used()
        disks = {}
        for name, mount in (("temporary", config.temporary), ("persistent", config.persistent)):
            try:
                disks[name + "UsedBytes"] = disk_used(mount)
            except CollectionError as error:
                raise CollectionError(f"{name.upper()}_{error}") from None
        watermark = {"memoryUsedBytes": memory, **disks}
    except CollectionError as error:
        water_error = str(error)
    reports.append(make_report(config, "NODE_WATERMARK", config.node_key, water_time, watermark, error=water_error))

    docker_time = utc_now()
    docker_ok = True
    try:
        states = container_states(config)
        known_containers.clear()
        known_containers.update(states)
        for container, state in states.items():
            if state in CONTAINER_STATES:
                reports.append(make_report(config, "CONTAINER", container, docker_time, {"running": state == "running"}))
            else:
                docker_ok = False
                reports.append(make_report(config, "CONTAINER", container, docker_time, None,
                                           error="DOCKER_STATE_UNAVAILABLE"))
    except CollectionError as error:
        docker_ok = False
        LOG.warning("COLLECTION_FAILED event=CONTAINER reason=%s previously_known=%d", error, len(known_containers))
        for container in sorted(known_containers):
            reports.append(make_report(config, "CONTAINER", container, docker_time, None, error=str(error)))

    return reports, not gpu_errors and water_error is None and docker_ok


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Reporter:
    def __init__(self, config: Config, token: str):
        if not token or not re.fullmatch(r"[!-~]+", token):
            raise ValueError(f"set {TOKEN_ENV} to a valid Bearer token")
        self.config = config
        self.token = token
        self.opener = build_opener(ProxyHandler({}), NoRedirect)

    def send(self, report: dict) -> dict:
        # Construct the payload once so lost responses always retry the identical observation.
        request = Request(
            api_url(self.config.api_url), data=json.dumps(report, ensure_ascii=True, allow_nan=False).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + self.token}, method="POST",
        )
        for attempt in range(1, self.config.attempts + 1):
            try:
                return self._send_once(request)
            except UploadError as error:
                if not error.retryable or attempt == self.config.attempts:
                    raise
                LOG.warning("UPLOAD_RETRY event=%s resource=%s attempt=%d reason=%s",
                            report["eventType"], report["resourceId"], attempt, error)
                time.sleep(0.25 * 2 ** (attempt - 1))
        raise AssertionError("Invalid retry limit")

    def _send_once(self, request: Request) -> dict:
        try:
            with self.opener.open(request, timeout=self.config.request_timeout) as response:
                raw = response.read(65537)
        except HTTPError as error:
            status = error.code
            error.close()
            raise UploadError(f"HTTP_{status}", status in RETRYABLE_HTTP) from None
        except (URLError, OSError, http.client.HTTPException) as error:
            reason = error.reason if isinstance(error, URLError) else error
            if isinstance(reason, ssl.SSLCertVerificationError):
                raise UploadError("TLS_CERTIFICATE_INVALID") from None
            if isinstance(reason, (TimeoutError, http.client.IncompleteRead)):
                raise UploadError("HTTP_TIMEOUT_OR_INCOMPLETE", retryable=True) from None
            raise UploadError("NETWORK_UNAVAILABLE", retryable=True) from None
        if len(raw) > 65536:
            raise UploadError("INVALID_API_RESPONSE")
        try:
            result = json.loads(raw)
        except (ValueError, UnicodeError):
            raise UploadError("INVALID_API_RESPONSE") from None
        if not isinstance(result, dict) or type(result.get("code")) is not int:
            raise UploadError("INVALID_API_RESPONSE")
        if result["code"] != 0:
            message = result.get("msg")
            # Log only the backend's structured prefix, without echoing arbitrary response text.
            reason = re.match(r"[A-Z][A-Z0-9_]{1,63}(?=[：:\s]|$)", message) if isinstance(message, str) else None
            raise UploadError(reason.group() if reason else f"API_REJECTED_{result['code']}")
        data = result.get("data")
        if not isinstance(data, dict) or type(data.get("observationId")) is not int or data["observationId"] <= 0:
            raise UploadError("INVALID_API_RECEIPT")
        return data


def run_round(config: Config, reporter: Reporter, known_containers: set[str]) -> bool:
    reports, collection_ok = collect_round(config, known_containers)
    sent = 0
    for report in reports:
        try:
            reporter.send(report)
            sent += 1
        except UploadError as error:
            LOG.error("UPLOAD_FAILED event=%s resource=%s timestamp=%s reason=%s",
                      report["eventType"], report["resourceId"], report["timestamp"], error)
    LOG.info("ROUND_FINISHED timestamp=%s reports=%d uploaded=%d collection_ok=%s",
             reports[0]["timestamp"], len(reports), sent, collection_ok)
    return collection_ok and sent == len(reports)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True, help="JSON configuration, without credentials")
    parser.add_argument("--watch", action="store_true", help="Keep collecting at the configured interval")
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)sZ %(levelname)s %(message)s")
    logging.Formatter.converter = time.gmtime
    try:
        config = load_config(args.config)
        if not hasattr(os, "fstatvfs") or not hasattr(os, "O_DIRECTORY"):
            raise ValueError("run the node collector on the A800 Linux host")
        reporter = Reporter(config, os.environ.get(TOKEN_ENV, ""))
    except json.JSONDecodeError as error:
        LOG.error("CONFIG_INVALID JSON at line=%d column=%d", error.lineno, error.colno)
        return 2
    except (UnicodeError, OSError):
        LOG.error("CONFIG_UNREADABLE")
        return 2
    except ValueError as error:
        LOG.error("CONFIG_INVALID %s", error)
        return 2

    known_containers: set[str] = set()
    try:
        while True:
            start = time.monotonic()
            success = run_round(config, reporter, known_containers)
            if not args.watch:
                return 0 if success else 1
            delay = start + config.interval - time.monotonic()
            if delay <= 0:
                LOG.warning("ROUND_OVERRUN interval_seconds=%d", config.interval)
                delay = config.interval
            time.sleep(delay)
    except KeyboardInterrupt:
        LOG.info("COLLECTOR_STOPPED")
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
