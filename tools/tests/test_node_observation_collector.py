import contextlib
from dataclasses import replace
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import call, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import collect_node_observations as collector

TOKEN = "local-fake-admin-token"
GPU_CSV = """GPU-DEMO-0, 0, Disabled, Enabled, 0, 0, 180, 81920
GPU-DEMO-1, 1, Disabled, Enabled, 0, 0, 0, 81920
"""
REMAP_CSV = """GPU-DEMO-0, No, No
GPU-DEMO-1, No, No
"""
GPU_XML = """<?xml version="1.0"?>
<!DOCTYPE nvidia_smi_log SYSTEM "nvsmi_device_v12.dtd">
<nvidia_smi_log>
  <gpu id="00000000:00:01.0">
    <uuid>GPU-DEMO-0</uuid><gpu_recovery_action>None</gpu_recovery_action>
    <processes><process_info><pid>123</pid><type>C</type></process_info></processes>
  </gpu>
  <gpu id="00000000:00:02.0"><uuid>GPU-DEMO-1</uuid><processes></processes></gpu>
</nvidia_smi_log>
"""
CONTAINER = "a" * 64
EXITED = "b" * 64
DOCKER_OUTPUT = f"{CONTAINER}\trunning\n{EXITED}\texited\n"
MEMINFO = "MemTotal:  1048576 kB\nMemFree:  1128 kB\nMemAvailable:  524288 kB\n"
MOUNTS = (
    "22 1 8:1 / / rw - ext4 /dev/root rw\n"
    "41 22 8:2 / /mnt/temp\\040disk rw - ext4 /dev/temp rw\n"
    "42 22 8:3 / /mnt/persistent rw - ext4 /dev/persist rw\n"
)


def configuration(address="http://127.0.0.1:9876" + collector.ENDPOINT):
    return {
        "apiUrl": address, "nodeId": 1, "nodeKey": "a800-demo",
        "gpus": [{"uuid": f"GPU-DEMO-{index}", "localIndex": index} for index in range(2)],
        "mounts": {
            "temporary": {"path": "/mnt/temp disk", "source": "/dev/temp"},
            "persistent": {"path": "/mnt/persistent", "source": "/dev/persist"},
        },
        "sources": {"GPU_OBSERVATION": "TEST_GPU", "NODE_WATERMARK": "TEST_WATERMARK",
                    "RESOURCE_USAGE_LOG": "TEST_CONTAINER"},
        "intervalSeconds": 10, "evidenceMaxAgeSeconds": 30, "testOnly": True,
    }


def load(data):
    with tempfile.TemporaryDirectory() as folder:
        path = Path(folder) / "collector.json"
        path.write_text(json.dumps(data), encoding="utf-8")
        return collector.load_config(path)


@contextlib.contextmanager
def sample_node(*, gpu_csv=GPU_CSV, remap_csv=REMAP_CSV, gpu_xml=GPU_XML,
                docker=DOCKER_OUTPUT, meminfo=MEMINFO, mountinfo=MOUNTS, temporary_mount_id=41):
    output = {collector.GPU_QUERY: gpu_csv, collector.GPU_REMAP_QUERY: remap_csv,
              collector.GPU_PROCESSES: gpu_xml, collector.DOCKER_QUERY: docker}
    proc = {"/proc/meminfo": meminfo, "/proc/self/mountinfo": mountinfo,
            "/proc/self/fdinfo/3": f"pos:\t0\nmnt_id:\t{temporary_mount_id}\nino:\t1\n",
            "/proc/self/fdinfo/4": "mnt_id:\t42\n"}

    def command(argv, timeout, reason):
        result = output[argv]
        if isinstance(result, Exception):
            raise result
        return result

    stats = {3: SimpleNamespace(f_blocks=100, f_bfree=75, f_frsize=4096),
             4: SimpleNamespace(f_blocks=200, f_bfree=125, f_frsize=4096)}
    host = SimpleNamespace(O_RDONLY=0, O_DIRECTORY=1, O_NOFOLLOW=2,
                           open=lambda path, flags: {"/mnt/temp disk": 3, "/mnt/persistent": 4}[path],
                           close=lambda fd: None, fstatvfs=stats.__getitem__)
    with patch.object(collector, "run_command", side_effect=command), \
            patch.object(collector, "read_text", side_effect=proc.__getitem__), \
            patch.object(collector, "os", host):
        yield


def by_identity(reports):
    return {(report["eventType"], report["resourceId"]): report for report in reports}


class ConfigTest(unittest.TestCase):
    def test_loads_shipped_example(self):
        config = collector.load_config(Path(collector.__file__).with_name("node_observation_collector.example.json"))
        self.assertFalse(config.test_only)
        self.assertLess(config.interval, 30)

    def test_rejects_http_credentials_duplicate_identity_and_stale_interval(self):
        for values in (
            {"apiUrl": "http://remote.invalid" + collector.ENDPOINT},
            {"apiUrl": "https://user:secret@remote.invalid" + collector.ENDPOINT},
            {"apiUrl": "https://remote.invalid/api/compute/another"},
            {"gpus": [{"uuid": "GPU-A", "localIndex": 0}, {"uuid": "GPU-B", "localIndex": 0}]},
            {"intervalSeconds": 30},
            {"testOnly": 1},
            {"token": TOKEN},
        ):
            with self.subTest(values=values), self.assertRaises(ValueError):
                load(configuration() | values)

    def test_read_only_command_checks_timeout_and_does_not_inherit_the_api_token(self):
        with patch.dict(collector.os.environ, {collector.TOKEN_ENV: TOKEN, "DOCKER_HOST": "tcp://other.invalid"}), \
                patch.object(collector.subprocess, "run", side_effect=subprocess.TimeoutExpired(collector.DOCKER_QUERY, 1)) as run:
            with self.assertRaisesRegex(collector.CollectionError, "DOCKER_LIST_TIMEOUT"):
                collector.run_command(collector.DOCKER_QUERY, 1, "DOCKER_LIST")
            self.assertNotIn(collector.TOKEN_ENV, run.call_args.kwargs["env"])
            self.assertNotIn("DOCKER_HOST", run.call_args.kwargs["env"])
            self.assertEqual(collector.DOCKER_QUERY, run.call_args.args[0])


class CollectionTest(unittest.TestCase):
    def setUp(self):
        self.config = load(configuration())

    def test_round_builds_the_four_contracts_and_uses_gpu_processes_at_zero_percent(self):
        with sample_node():
            reports, ok = collector.collect_round(self.config, set())
        self.assertTrue(ok)
        lookup = by_identity(reports)
        self.assertEqual({"GPU", "NODE_WATERMARK", "CONTAINER", "HEARTBEAT"}, {key[0] for key in lookup})
        busy = lookup["GPU", "GPU-DEMO-0"]
        self.assertEqual({"healthy": True, "occupied": True, "utilizationPercent": 0,
                          "vramUsedBytes": 180 << 20}, busy["value"])
        self.assertFalse(lookup["GPU", "GPU-DEMO-1"]["value"]["occupied"])
        self.assertEqual(0, busy["localIndex"])
        self.assertEqual("TEST_GPU", busy["source"])
        self.assertEqual({"memoryUsedBytes": 524288 << 10, "temporaryUsedBytes": 25 * 4096,
                          "persistentUsedBytes": 75 * 4096}, lookup["NODE_WATERMARK", "a800-demo"]["value"])
        self.assertEqual({"running": True}, lookup["CONTAINER", CONTAINER]["value"])
        self.assertEqual({"running": False}, lookup["CONTAINER", EXITED]["value"])
        self.assertEqual({"alive": True}, reports[0]["value"])
        required = {"subjectId", "resourceId", "eventType", "timestamp", "value", "source", "testOnly"}
        for report in reports:
            self.assertEqual(required | ({"localIndex"} if report["eventType"] == "GPU" else set()), report.keys())
            self.assertEqual(1, report["subjectId"])
            self.assertTrue(report["testOnly"])
            self.assertEqual(timedelta(0), datetime.fromisoformat(report["timestamp"]).utcoffset())
        self.assertNotIn("<process_info>", json.dumps(reports))

    def test_vram_occupancy_unhealthy_card_and_optional_metrics(self):
        csv_output = GPU_CSV.replace("0, 0, 180", "3, [N/A], 180").replace(
            "GPU-DEMO-1, 1, Disabled, Enabled, 0, 0, 0, 81920",
            "GPU-DEMO-1, 1, Disabled, Enabled, 0, [N/A], [N/A], 81920",
        )
        xml = GPU_XML.replace("<process_info><pid>123</pid><type>C</type></process_info>", "")
        with sample_node(gpu_csv=csv_output, gpu_xml=xml):
            values, errors = collector.read_gpu_reports(self.config)
        self.assertEqual({}, errors)
        self.assertEqual({"healthy": False, "occupied": True, "vramUsedBytes": 180 << 20}, values["GPU-DEMO-0"])
        self.assertEqual({"healthy": True, "occupied": False}, values["GPU-DEMO-1"])

    def test_bad_gpu_does_not_mask_other_cards_or_fabricate_an_idle_reading(self):
        cases = (
            ({"gpu_csv": GPU_CSV.replace("GPU-DEMO-0, 0", "GPU-DEMO-0, 7")}, "GPU_IDENTITY_MISMATCH"),
            ({"gpu_csv": GPU_CSV.replace("GPU-DEMO-0, 0, Disabled", "GPU-DEMO-0, 0, Enabled")}, "GPU_MIG_UNSUPPORTED"),
            ({"gpu_xml": GPU_XML.replace("<processes><process_info><pid>123</pid><type>C</type></process_info></processes>",
                                        "<processes>N/A</processes>")}, "GPU_OCCUPANCY_UNAVAILABLE"),
            ({"remap_csv": REMAP_CSV.replace("GPU-DEMO-0, No", "GPU-DEMO-0, N/A")}, "GPU_HEALTH_UNAVAILABLE"),
        )
        for kwargs, code in cases:
            with self.subTest(code=code), sample_node(**kwargs):
                reports, ok = collector.collect_round(self.config, set())
                lookup = by_identity(reports)
                self.assertFalse(ok)
                self.assertEqual("ERROR", lookup["GPU", "GPU-DEMO-0"]["status"])
                self.assertEqual(code, lookup["GPU", "GPU-DEMO-0"]["errorCode"])
                self.assertIsNone(lookup["GPU", "GPU-DEMO-0"]["value"])
                self.assertFalse(lookup["GPU", "GPU-DEMO-1"]["value"]["occupied"])
                self.assertTrue(lookup["HEARTBEAT", "a800-demo"]["value"]["alive"])

    def test_absent_mount_and_wrong_source_never_fall_back_to_other_filesystem(self):
        for args in ({"temporary_mount_id": 22}, {"mountinfo": MOUNTS.replace("/dev/temp", "/dev/different")}):
            with self.subTest(args=args), sample_node(**args):
                reports, ok = collector.collect_round(self.config, set())
            self.assertFalse(ok)
            lookup = by_identity(reports)
            self.assertEqual("TEMPORARY_MOUNT_MISMATCH", lookup["NODE_WATERMARK", "a800-demo"]["errorCode"])
            self.assertIsNone(lookup["NODE_WATERMARK", "a800-demo"]["value"])
            self.assertEqual({"running": True}, lookup["CONTAINER", CONTAINER]["value"])

    def test_known_containers_report_error_when_docker_disappears(self):
        known = set()
        with sample_node():
            collector.collect_round(self.config, known)
        with sample_node(gpu_csv=collector.CollectionError("GPU_QUERY_TIMEOUT"), meminfo="MemTotal: 4 kB\n",
                         docker=collector.CollectionError("DOCKER_LIST_FAILED")):
            reports, ok = collector.collect_round(self.config, known)
        self.assertFalse(ok)
        self.assertEqual({"alive": True}, reports[0]["value"])
        lookup = by_identity(reports)
        for event, resource, reason in (
            ("GPU", "GPU-DEMO-0", "GPU_QUERY_TIMEOUT"),
            ("GPU", "GPU-DEMO-1", "GPU_QUERY_TIMEOUT"),
            ("NODE_WATERMARK", "a800-demo", "MEMINFO_INVALID"),
            ("CONTAINER", CONTAINER, "DOCKER_LIST_FAILED"),
            ("CONTAINER", EXITED, "DOCKER_LIST_FAILED"),
        ):
            self.assertEqual(reason, lookup[event, resource]["errorCode"])
            self.assertIsNone(lookup[event, resource]["value"])

    def test_bad_container_status_reports_error_for_known_id(self):
        with sample_node(docker=f"{CONTAINER}\tunknown\n{EXITED}\texited\n"):
            reports, ok = collector.collect_round(self.config, set())
        self.assertFalse(ok)
        lookup = by_identity(reports)
        self.assertEqual("DOCKER_STATE_UNAVAILABLE", lookup["CONTAINER", CONTAINER]["errorCode"])
        self.assertEqual({"running": False}, lookup["CONTAINER", EXITED]["value"])


@contextlib.contextmanager
def fake_api(replies=()):
    received, stored = [], {}
    lock = threading.Lock()
    second_request = threading.Event()

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            raw = self.rfile.read(int(self.headers["Content-Length"]))
            body = json.loads(raw)
            identity = tuple(body[field] for field in ("subjectId", "source", "eventType", "resourceId", "timestamp"))
            with lock:
                index = len(received)
                received.append((self.path, self.headers.get("Authorization"), raw))
                if index:
                    second_request.set()
                reply = replies[index] if index < len(replies) else "accept"
                if reply in ("accept", "timeout_after_save"):
                    if identity in stored and stored[identity][0] != raw:
                        code, data = 200, {"code": 500, "msg": "OBSERVATION_CONFLICT"}
                    else:
                        _, obs_id = stored.setdefault(identity, (raw, len(stored) + 1))
                        code, data = 200, {"code": 0, "data": {"observationId": obs_id}}
                else:
                    code, data = reply
            if reply == "timeout_after_save":
                second_request.wait(3)
                return
            payload = json.dumps(data).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Content-Type", "application/json")
            if code == 302:
                self.send_header("Location", self.path)
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, fmt, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as http:
        thread = threading.Thread(target=http.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{http.server_port}{collector.ENDPOINT}", received, stored
        finally:
            second_request.set()
            http.shutdown()
            thread.join()


class UploadTest(unittest.TestCase):
    def report(self, config):
        return collector.make_report(config, "HEARTBEAT", config.node_key, collector.utc_now(), {"alive": True})

    def test_full_round_posts_every_report_including_the_error_to_loopback(self):
        for mount_id in (41, 22):
            with self.subTest(mount_id=mount_id), fake_api() as (url, requests, stored), \
                    sample_node(temporary_mount_id=mount_id):
                config = load(configuration(url))
                self.assertEqual(mount_id == 41, collector.run_round(config, collector.Reporter(config, TOKEN), set()))
                self.assertEqual(6, len(requests))
                self.assertEqual(6, len(stored))
                self.assertTrue(all(path == collector.ENDPOINT and auth == "Bearer " + TOKEN
                                    for path, auth, _ in requests))
                lookup = by_identity(json.loads(raw) for _, _, raw in requests)
                water = lookup["NODE_WATERMARK", "a800-demo"]
                if mount_id == 41:
                    self.assertEqual(25 * 4096, water["value"]["temporaryUsedBytes"])
                    self.assertNotIn("status", water)
                else:
                    self.assertIsNone(water["value"])
                    self.assertEqual("ERROR", water["status"])
                self.assertTrue(lookup["HEARTBEAT", "a800-demo"]["value"]["alive"])

    def test_timeout_after_acceptance_replays_identical_payload_and_one_receipt(self):
        with fake_api(("timeout_after_save",)) as (url, requests, stored):
            config = replace(load(configuration(url)), request_timeout=0.4)
            with patch.object(collector.time, "sleep"):
                result = collector.Reporter(config, TOKEN).send(self.report(config))
        self.assertEqual(1, result["observationId"])
        self.assertEqual(2, len(requests))
        self.assertEqual(requests[0][2], requests[1][2])
        self.assertEqual(1, len(stored))

    def test_temporary_http_failure_retries_only_up_to_limit(self):
        replies = ((503, {}),) * 5
        with fake_api(replies) as (url, requests, stored), patch.object(collector.time, "sleep"):
            config = replace(load(configuration(url)), attempts=2)
            with self.assertRaisesRegex(collector.UploadError, "HTTP_503"):
                collector.Reporter(config, TOKEN).send(self.report(config))
        self.assertEqual(2, len(requests))
        self.assertEqual(requests[0][2], requests[1][2])
        self.assertEqual(0, len(stored))

    def test_permissions_business_rejection_and_redirect_are_reported_without_retry(self):
        for reply, reason in (((401, {}), "HTTP_401"), ((403, {}), "HTTP_403"),
                              ((302, {}), "HTTP_302"),
                              ((200, {"code": 500, "msg": "SOURCE_MISMATCH：raw response"}), "SOURCE_MISMATCH"),
                              ((200, {"code": 500, "msg": "VALUE_OUT_OF_RANGE：memoryUsedBytes"}), "VALUE_OUT_OF_RANGE")):
            with self.subTest(reason=reason), fake_api((reply,)) as (url, requests, stored):
                config = load(configuration(url))
                with self.assertRaisesRegex(collector.UploadError, f"^{reason}$"):
                    collector.Reporter(config, TOKEN).send(self.report(config))
            self.assertEqual(1, len(requests))
            self.assertEqual(0, len(stored))

    def test_failed_upload_does_not_skip_later_resources(self):
        with fake_api(((403, {}),)) as (url, requests, stored), sample_node():
            config = load(configuration(url))
            self.assertFalse(collector.run_round(config, collector.Reporter(config, TOKEN), set()))
        self.assertEqual(6, len(requests))
        self.assertEqual(5, len(stored))


class RunModeTest(unittest.TestCase):
    def test_single_round_exit_codes_and_watch_cadence(self):
        config = load(configuration())
        with patch.dict(collector.os.environ, {collector.TOKEN_ENV: TOKEN}), \
                patch.object(collector.os, "fstatvfs", create=True), \
                patch.object(collector.os, "O_DIRECTORY", 1, create=True), \
                patch.object(collector, "load_config", return_value=config), \
                patch.object(collector, "Reporter"):
            with patch.object(sys, "argv", ["collector", "--config", "fixture.json"]), \
                    patch.object(collector, "run_round", side_effect=[True, False]) as run:
                self.assertEqual(0, collector.main())
                self.assertEqual(1, collector.main())
                self.assertEqual(2, run.call_count)
            with patch.object(sys, "argv", ["collector", "--config", "fixture.json", "--watch"]), \
                    patch.object(collector, "run_round", side_effect=[False, True]) as run, \
                    patch.object(collector.time, "monotonic", side_effect=[100, 102, 110, 122]), \
                    patch.object(collector.time, "sleep", side_effect=[None, KeyboardInterrupt]) as sleep:
                self.assertEqual(130, collector.main())
                self.assertEqual([call(8), call(10)], sleep.call_args_list)
                self.assertIs(run.call_args_list[0].args[2], run.call_args_list[1].args[2])


if __name__ == "__main__":
    unittest.main()
