import base64
import contextlib
import copy
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch
import urllib.error
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / "central_release.py"
spec = importlib.util.spec_from_file_location("central_release", SCRIPT)
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)
DEPLOYMENT_ID = "04ca2b24-b9fc-4075-9efb-3621d6039f93"
COMMIT = "a" * 40


def response(data):
    return io.BytesIO(json.dumps(data).encode())


class Clock:
    def __init__(self):
        self.now = 0

    def sleep(self, seconds):
        self.now += seconds


class CentralReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.output = self.root / "receipt"
        self.files = {path: path.encode() for path in release.expected_files("0.4.0")}
        self.receipt = {"schema": 1, "tag": "v0.4.0", "version": "0.4.0",
                        "deployment_id": DEPLOYMENT_ID, "repository": "floci-io/floci-core",
                        "source_commit": COMMIT, "upload_run_id": "123",
                        "files": {p: hashlib.sha256(data).hexdigest() for p, data in self.files.items()}}
        self.environment = patch.dict(os.environ, {
            "GITHUB_REPOSITORY": "floci-io/floci-core", "GITHUB_RUN_ID": "123",
            "GITHUB_RUN_ATTEMPT": "1", "GH_TOKEN": "github-secret",
            "CENTRAL_USERNAME": "publisher-user", "CENTRAL_TOKEN": "publisher-token",
            "MAVEN_CENTRAL_USERNAME": "publisher-user", "MAVEN_CENTRAL_PASSWORD": "publisher-token",
            "MAVEN_GPG_PASSPHRASE": "signing-secret", "GITHUB_STEP_SUMMARY": str(self.root / "summary"),
        })
        self.environment.start()
        self.addCleanup(self.environment.stop)
        self.git = patch.object(release.subprocess, "check_output", return_value=COMMIT + "\n")
        self.git.start()
        self.addCleanup(self.git.stop)

    def status(self, state, **extra):
        return {"deploymentId": DEPLOYMENT_ID, "deploymentState": state,
                "purls": [f"pkg:maven/io.floci/{a}@0.4.0" for a in release.MODULES], **extra}

    def bundle(self):
        path = self.root / "target/central-publishing/central-bundle.zip"
        path.parent.mkdir(parents=True)
        with zipfile.ZipFile(path, "w") as archive:
            for name, data in self.files.items():
                archive.writestr(name, data)

    def pom(self, version="0.4.0", wait="uploaded"):
        (self.root / "pom.xml").write_text(f'''<project xmlns="http://maven.apache.org/POM/4.0.0">
            <version>{version}</version><profiles><profile><id>release</id><build><plugins><plugin>
            <artifactId>central-publishing-maven-plugin</artifactId><configuration>
            <autoPublish>true</autoPublish><waitUntil>{wait}</waitUntil>
            </configuration></plugin></plugins></build></profile></profiles></project>''')

    def confirm(self, network, timeout=2):
        clock = Clock()
        with patch.object(release, "request", side_effect=network), \
                patch.object(release.time, "monotonic", side_effect=lambda: clock.now), \
                patch.object(release.time, "sleep", side_effect=clock.sleep), \
                patch.object(release.subprocess, "Popen") as process, \
                contextlib.redirect_stdout(io.StringIO()):
            code = release.confirm(self.receipt, self.output, timeout=timeout, interval=1)
        process.assert_not_called()
        return code

    def test_confirm_transitions_and_checks_all_signed_files_without_upload(self):
        states = iter(["VALIDATING", "PUBLISHING", "PUBLISHED"])
        calls = []

        def network(url, **kwargs):
            calls.append((url, kwargs))
            if url.startswith(release.PORTAL):
                self.assertEqual(kwargs["method"], "POST")
                self.assertTrue(kwargs["authorization"].startswith("Bearer "))
                return response(self.status(next(states)))
            self.assertEqual(kwargs, {})  # Public repository requests carry no publisher credentials.
            return io.BytesIO(self.files[url.removeprefix(release.REPOSITORY)])

        self.assertEqual(self.confirm(network), 0)
        public = [url for url, _ in calls if url.startswith(release.REPOSITORY)]
        self.assertEqual(len(public), 28)  # Matched files are cached during a confirmation run.
        self.assertTrue(json.loads((self.output / "confirmation.json").read_text())["confirmed"])
        self.assertTrue(all("/upload" not in url and "/deployment/" not in url for url, _ in calls))

    def test_timeout_then_resume_same_deployment(self):
        def pending(url, **kwargs):
            if url.startswith(release.PORTAL):
                return response(self.status("PUBLISHING"))
            raise urllib.error.HTTPError(url, 404, "missing", {}, None)

        self.assertEqual(self.confirm(pending), 2)
        self.assertEqual(json.loads((self.output / "confirmation.json").read_text())["deployment_id"], DEPLOYMENT_ID)
        self.assertIn("Do not repeat the upload", (self.root / "summary").read_text())

        def available(url, **kwargs):
            if url.startswith(release.PORTAL):
                return response(self.status("PUBLISHED"))
            return io.BytesIO(self.files[url.removeprefix(release.REPOSITORY)])

        self.assertEqual(self.confirm(available), 0)

    def test_published_waits_for_repository_propagation(self):
        attempts = 0

        def network(url, **kwargs):
            nonlocal attempts
            if url.startswith(release.PORTAL):
                attempts += 1
                return response(self.status("PUBLISHED"))
            if attempts == 1:
                raise urllib.error.HTTPError(url, 404, "missing", {}, None)
            return io.BytesIO(self.files[url.removeprefix(release.REPOSITORY)])

        self.assertEqual(self.confirm(network), 0)
        self.assertEqual(attempts, 2)

    def test_public_files_do_not_override_publishing_state(self):
        def network(url, **kwargs):
            if url.startswith(release.PORTAL):
                return response(self.status("PUBLISHING"))
            return io.BytesIO(self.files[url.removeprefix(release.REPOSITORY)])

        self.assertEqual(self.confirm(network), 2)

    def test_failed_or_wrong_deployment_and_coordinates_stop_confirmation(self):
        statuses = [self.status("FAILED"), self.status("PUBLISHED", deploymentId="wrong"),
                    self.status("PUBLISHED", purls=["pkg:maven/other/project@1.0.0"]),
                    self.status("UNKNOWN")]
        for status in statuses:
            with self.subTest(status=status), self.assertRaises(release.ReleaseError):
                self.confirm(lambda *a, **k: response(status))

    def test_retry_temporary_status_and_repository_errors(self):
        attempts = 0

        def network(url, **kwargs):
            nonlocal attempts
            if url.startswith(release.PORTAL):
                attempts += 1
                if attempts == 1:
                    raise urllib.error.HTTPError(url, 503, "sensitive body", {}, None)
                return response(self.status("PUBLISHED"))
            if attempts == 1:
                raise urllib.error.URLError("temporary connection failure")
            return io.BytesIO(self.files[url.removeprefix(release.REPOSITORY)])

        self.assertEqual(self.confirm(network), 0)

    def test_auth_failure_stops_without_leaking_server_body(self):
        def denied(url, **kwargs):
            raise urllib.error.HTTPError(url, 401, "publisher-token", {}, None)

        with self.assertRaisesRegex(release.ReleaseError, "HTTP 401") as error:
            self.confirm(denied)
        self.assertNotIn("publisher-token", str(error.exception))

    def test_mismatched_public_file_fails(self):
        def network(url, **kwargs):
            return response(self.status("PUBLISHED")) if url.startswith(release.PORTAL) else io.BytesIO(b"wrong")

        with self.assertRaisesRegex(release.ReleaseError, "differs"):
            self.confirm(network)

    def test_receipt_matches_tag_run_repository_and_immutable_source(self):
        path = self.output / "deployment.json"
        release.write_json(path, self.receipt)
        with patch.object(release, "request", return_value=response({"path": ".github/workflows/release.yml@main",
                                                                    "event": "workflow_dispatch"})):
            self.assertEqual(release.load_receipt(path, "v0.4.0", "123", self.root), self.receipt)
        for field, value in [("tag", "v9.9.9"), ("upload_run_id", "999"),
                             ("repository", "other/repo"), ("source_commit", "b" * 40), ("files", {})]:
            altered = copy.deepcopy(self.receipt)
            altered[field] = value
            release.write_json(path, altered)
            with self.subTest(field=field), self.assertRaises(release.ReleaseError):
                release.load_receipt(path, "v0.4.0", "123", self.root)

    def test_receipt_cannot_come_from_a_pull_request_artifact(self):
        path = self.output / "deployment.json"
        release.write_json(path, self.receipt)
        runs = [{"path": ".github/workflows/ci.yml@main", "event": "workflow_dispatch"},
                {"path": ".github/workflows/release.yml@main", "event": "pull_request"},
                {"path": ".github/workflows/release.yml.other@main", "event": "workflow_dispatch"}]
        for run in runs:
            with self.subTest(run=run), patch.object(release, "request", return_value=response(run)), \
                    self.assertRaisesRegex(release.ReleaseError, "original Release"):
                release.load_receipt(path, "v0.4.0", "123", self.root)

    def test_receipt_accepts_bare_and_ref_suffixed_release_workflow_paths(self):
        path = self.output / "deployment.json"
        release.write_json(path, self.receipt)
        for suffix in ["", "@main", "@refs/heads/main", "@refs/tags/v0.4.0", "@" + COMMIT]:
            run = {"path": ".github/workflows/release.yml" + suffix, "event": "workflow_dispatch"}
            with self.subTest(suffix=suffix), patch.object(release, "request", return_value=response(run)):
                self.assertEqual(release.load_receipt(path, "v0.4.0", "123", self.root), self.receipt)

    def test_cli_ref_suffixed_upload_run_reaches_confirmation_without_upload(self):
        path = self.output / "deployment.json"
        release.write_json(path, self.receipt)
        calls = []

        def network(url, **kwargs):
            calls.append(url)
            if url.startswith("https://api.github.com/"):
                return response({"path": ".github/workflows/release.yml@main", "event": "workflow_dispatch"})
            if url.startswith(release.PORTAL):
                return response(self.status("PUBLISHED"))
            return io.BytesIO(self.files[url.removeprefix(release.REPOSITORY)])

        args = [str(SCRIPT), "confirm", "--receipt", str(path), "--source", str(self.root),
                "--output", str(self.output), "--tag", "v0.4.0", "--upload-run-id", "123"]
        with patch.object(sys, "argv", args), patch.object(release, "request", side_effect=network), \
                patch.object(release.subprocess, "Popen") as upload, \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(release.main(), 0)
        upload.assert_not_called()
        self.assertTrue(any(url.startswith(release.PORTAL) for url in calls))
        self.assertTrue(json.loads((self.output / "confirmation.json").read_text())["confirmed"])

    def test_snapshot_tag_mismatch_and_old_wait_configuration_refused_before_network(self):
        with patch.object(release, "request") as network:
            for tag, version, wait in [("v0.4.0-SNAPSHOT", "0.4.0-SNAPSHOT", "uploaded"),
                                       ("v0.4.0", "0.3.0", "uploaded"),
                                       ("v0.4.0", "0.4.0", "published")]:
                self.pom(version, wait)
                with self.subTest(tag=tag, version=version, wait=wait), self.assertRaises(release.ReleaseError):
                    release.preflight(self.root, tag)
            network.assert_not_called()

    def test_upload_rerun_and_prior_receipt_refused(self):
        self.pom()
        with patch.dict(os.environ, {"GITHUB_RUN_ATTEMPT": "2"}), \
                self.assertRaisesRegex(release.ReleaseError, "Do not rerun"):
            release.preflight(self.root, "v0.4.0")
        with patch.object(release, "request", return_value=response({"total_count": 1})), \
                self.assertRaisesRegex(release.ReleaseError, "receipt already exists"):
            release.preflight(self.root, "v0.4.0")

    def test_existing_public_version_refused(self):
        with patch.object(release, "request", side_effect=[response({"total_count": 0}), io.BytesIO(b"pom")]), \
                self.assertRaisesRegex(release.ReleaseError, "already available"):
            self.pom()
            release.preflight(self.root, "v0.4.0")

    def test_preflight_retries_temporary_repository_errors(self):
        self.pom()
        failures = [urllib.error.HTTPError("public", 429, "limited", {}, None),
                    urllib.error.HTTPError("public", 503, "unavailable", {}, None),
                    urllib.error.URLError("temporary"), TimeoutError()]
        for failure in failures:
            calls = []

            def network(url, **kwargs):
                calls.append((url, kwargs))
                if url.startswith("https://api.github.com/"):
                    return response({"total_count": 0})
                self.assertEqual(kwargs, {})
                if len(calls) == 2:
                    raise failure
                raise urllib.error.HTTPError(url, 404, "missing", {}, None)

            with self.subTest(failure=type(failure).__name__), \
                    patch.object(release, "request", side_effect=network), \
                    patch.object(release.time, "sleep") as sleep:
                self.assertEqual(release.preflight(self.root, "v0.4.0"), "0.4.0")
            sleep.assert_called_once_with(1)
            self.assertEqual(len(calls), len(release.MODULES) + 2)

    def test_preflight_existing_version_after_retry_stops_before_maven(self):
        self.pom()
        limited = urllib.error.HTTPError("public", 429, "limited", {}, None)
        with patch.object(release, "request", side_effect=[response({"total_count": 0}),
                                                          limited, io.BytesIO(b"pom")]), \
                patch.object(release.time, "sleep") as sleep, \
                patch.object(release.subprocess, "Popen") as process, \
                self.assertRaisesRegex(release.ReleaseError, "already available"):
            release.upload(self.root, self.output, "v0.4.0")
        sleep.assert_called_once_with(1)
        process.assert_not_called()

    def test_preflight_retry_exhaustion_stops_before_maven(self):
        self.pom()
        calls = []

        def network(url, **kwargs):
            calls.append(url)
            if url.startswith("https://api.github.com/"):
                return response({"total_count": 0})
            raise urllib.error.HTTPError(url, 429, "limited", {}, None)

        with patch.object(release, "request", side_effect=network), \
                patch.object(release.time, "sleep") as sleep, \
                patch.object(release.subprocess, "Popen") as process, \
                self.assertRaisesRegex(release.ReleaseError, "HTTP 429"):
            release.upload(self.root, self.output, "v0.4.0")
        process.assert_not_called()
        self.assertEqual(len(calls), 7)
        self.assertEqual([call.args[0] for call in sleep.call_args_list], [1, 2, 4, 8, 16])
        self.assertFalse((self.output / "accepted.json").exists())

    def test_preflight_auth_failure_is_not_retried(self):
        self.pom()
        failure = urllib.error.HTTPError("public", 401, "private server body", {}, None)
        with patch.object(release, "request", side_effect=[response({"total_count": 0}), failure]) as network, \
                patch.object(release.time, "sleep") as sleep, \
                patch.object(release.subprocess, "Popen") as process, \
                self.assertRaisesRegex(release.ReleaseError, "HTTP 401"):
            release.upload(self.root, self.output, "v0.4.0")
        sleep.assert_not_called()
        process.assert_not_called()
        self.assertEqual(network.call_count, 2)

    def test_acceptance_recorded_even_when_maven_later_fails(self):
        self.bundle()
        process = MagicMock()
        def lines():
            yield f"[INFO] Uploaded bundle successfully, deployment name: Deployment, deploymentId: {DEPLOYMENT_ID}.\n"
            self.assertEqual(json.loads((self.output / "deployment.json").read_text())["deployment_id"], DEPLOYMENT_ID)
            yield "[ERROR] later reactor failure publisher-token signing-secret\n"
        process.stdout = lines()
        process.wait.return_value = 1
        mocked = MagicMock()
        mocked.__enter__.return_value = process
        log = io.StringIO()
        with patch.object(release, "preflight"), patch.object(release.subprocess, "Popen", return_value=mocked), \
                contextlib.redirect_stdout(log), self.assertRaises(release.ReleaseError):
            release.upload(self.root, self.output, "v0.4.0")
        self.assertEqual(len(json.loads((self.output / "deployment.json").read_text())["files"]), 28)
        self.assertNotIn("publisher-token", log.getvalue())
        self.assertNotIn("signing-secret", log.getvalue())

    def test_acceptance_id_survives_manifest_failure(self):
        process = MagicMock()
        process.stdout = [f"Uploaded bundle successfully, deploymentId: {DEPLOYMENT_ID}.\n"]
        mocked = MagicMock()
        mocked.__enter__.return_value = process
        log = io.StringIO()
        with patch.object(release, "preflight"), patch.object(release.subprocess, "Popen", return_value=mocked), \
                contextlib.redirect_stdout(log), \
                self.assertRaises(OSError):
            release.upload(self.root, self.output, "v0.4.0")
        self.assertEqual(json.loads((self.output / "accepted.json").read_text())["deployment_id"], DEPLOYMENT_ID)
        self.assertIn(DEPLOYMENT_ID, log.getvalue())
        self.assertIn(DEPLOYMENT_ID, (self.root / "summary").read_text())

    def test_successful_upload_runs_maven_once_and_records_receipt(self):
        self.bundle()
        process = MagicMock()
        process.stdout = [f"Uploaded bundle successfully, deploymentId: {DEPLOYMENT_ID}.\n"]
        process.wait.return_value = 0
        mocked = MagicMock()
        mocked.__enter__.return_value = process
        with patch.object(release, "preflight"), \
                patch.object(release.subprocess, "Popen", return_value=mocked) as launch, \
                contextlib.redirect_stdout(io.StringIO()):
            release.upload(self.root, self.output, "v0.4.0")
        launch.assert_called_once()
        self.assertEqual(launch.call_args.args[0], ["./mvnw", "-B", "-ntp", "-Prelease", "deploy"])
        self.assertEqual(json.loads((self.output / "deployment.json").read_text()), self.receipt)

    def test_maven_success_without_upload_acknowledgement_is_not_acceptance(self):
        process = MagicMock()
        process.stdout = ["BUILD SUCCESS\n"]
        process.wait.return_value = 0
        mocked = MagicMock()
        mocked.__enter__.return_value = process
        with patch.object(release, "preflight"), patch.object(release.subprocess, "Popen", return_value=mocked), \
                contextlib.redirect_stdout(io.StringIO()), self.assertRaises(release.ReleaseError):
            release.upload(self.root, self.output, "v0.4.0")
        self.assertFalse((self.output / "accepted.json").exists())

    def test_redaction_covers_bearer_credentials(self):
        encoded = base64.b64encode(b"publisher-user:publisher-token").decode()
        self.assertEqual(release.redact("Bearer " + encoded + " signing-secret github-secret"), "Bearer *** *** ***")


if __name__ == "__main__":
    unittest.main()
