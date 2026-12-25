"""Record one accepted upload, then confirm it without deploying again."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
import zipfile


PORTAL = "https://central.sonatype.com/api/v1/publisher/status"
REPOSITORY = "https://repo.maven.apache.org/maven2/"
MODULES = {
    "floci-core-parent": "pom", "floci-bom": "pom", "floci-core": "jar",
    "floci-core-deployment": "jar", "floci-build-tools": "jar",
}
TRANSIENT_HTTP = {408, 429, 500, 502, 503, 504}


class ReleaseError(Exception):
    pass


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def request(url, *, method="GET", authorization=None):
    headers = {"User-Agent": "floci-core-release"}
    if authorization:
        headers["Authorization"] = authorization
    req = urllib.request.Request(url, method=method, headers=headers)
    # Never forward publisher credentials through an HTTP redirect.
    return urllib.request.build_opener(NoRedirect).open(req, timeout=30)


def version_for(tag):
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag):
        raise ReleaseError("Use a stable release tag such as v0.4.0.")
    return tag[1:]


def expected_files(version):
    files = set()
    for artifact, packaging in MODULES.items():
        stem = f"io/floci/{artifact}/{version}/{artifact}-{version}"
        suffixes = [".pom"]
        if packaging == "jar":
            suffixes += [".jar", "-sources.jar", "-javadoc.jar"]
        for suffix in suffixes:
            files.update([stem + suffix, stem + suffix + ".asc"])
    return files


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(data, indent=2) + "\n")
    temporary.replace(path)


def summary(text):
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as output:
            output.write(text + "\n")


def public_files(files, deadline):
    """Cache successfully matched files in the caller; retry only missing files."""
    matched = []
    for path, digest in files.items():
        if time.monotonic() >= deadline:
            break
        try:
            with request(REPOSITORY + path) as response:
                actual = hashlib.sha256(response.read()).hexdigest()
        except urllib.error.HTTPError as error:
            if error.code == 404 or error.code in TRANSIENT_HTTP:
                continue
            raise ReleaseError(f"Repository check returned HTTP {error.code}.") from None
        except (urllib.error.URLError, TimeoutError):
            continue
        if actual != digest:
            raise ReleaseError(f"Published file differs from the accepted bundle: {path}")
        matched.append(path)
    return matched


def public_artifact_exists(path):
    for attempt in range(6):
        try:
            with request(REPOSITORY + path):
                return True
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return False
            if error.code not in TRANSIENT_HTTP or attempt == 5:
                raise ReleaseError(f"Release preflight returned HTTP {error.code}.") from None
        except (urllib.error.URLError, TimeoutError):
            if attempt == 5:
                raise ReleaseError("Release preflight could not reach the public repository.") from None
        time.sleep(2 ** attempt)


def preflight(source, tag):
    version = version_for(tag)
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    if ET.parse(source / "pom.xml").getroot().findtext("m:version", namespaces=ns) != version:
        raise ReleaseError("The tag and root POM version do not match.")
    publishing = ET.parse(source / "pom.xml").getroot().findall(
        "m:profiles/m:profile[m:id='release']/m:build/m:plugins/m:plugin", ns)
    if not any(plugin.findtext("m:artifactId", namespaces=ns) == "central-publishing-maven-plugin"
               and plugin.findtext("m:configuration/m:waitUntil", namespaces=ns) == "uploaded"
               and plugin.findtext("m:configuration/m:autoPublish", namespaces=ns) == "true"
               for plugin in publishing):
        raise ReleaseError("The release tag must include the upload-only publishing configuration.")
    if os.environ.get("GITHUB_RUN_ATTEMPT", "1") != "1":
        raise ReleaseError("Do not rerun an upload job. Resume the original run with Release confirmation.")
    repository = os.environ["GITHUB_REPOSITORY"]
    query = urllib.parse.urlencode({"name": "central-deployment-" + tag, "per_page": 100})
    with request(f"https://api.github.com/repos/{repository}/actions/artifacts?{query}",
                 authorization="Bearer " + os.environ["GH_TOKEN"]) as response:
        prior = json.load(response)
    if prior["total_count"]:
        raise ReleaseError("An accepted-upload receipt already exists for this tag. Use Release confirmation.")
    for artifact in MODULES:
        path = f"io/floci/{artifact}/{version}/{artifact}-{version}.pom"
        if public_artifact_exists(path):
            raise ReleaseError("This version is already available on Central. Do not upload it again.")
    return version


def record_receipt(source, output, tag, deployment_id):
    version = version_for(tag)
    # This bundle already exists when the plugin acknowledges the upload.
    bundle = source / "target/central-publishing/central-bundle.zip"
    files = {}
    with zipfile.ZipFile(bundle) as archive:
        for entry in archive.infolist():
            if not entry.is_dir() and entry.filename.endswith((".pom", ".jar", ".asc")):
                if entry.filename in files:
                    raise ReleaseError("Duplicate bundle entry.")
                files[entry.filename] = hashlib.sha256(archive.read(entry)).hexdigest()
    if set(files) != expected_files(version):
        raise ReleaseError("The accepted bundle does not contain the expected signed release files.")
    receipt = {
        "schema": 1, "repository": os.environ["GITHUB_REPOSITORY"],
        "upload_run_id": os.environ["GITHUB_RUN_ID"], "tag": tag, "version": version,
        "source_commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=source, text=True).strip(),
        "deployment_id": str(uuid.UUID(deployment_id)), "files": files,
    }
    write_json(output / "deployment.json", receipt)


def redact(line):
    values = [os.environ.get(key, "") for key in
              ["MAVEN_CENTRAL_USERNAME", "MAVEN_CENTRAL_PASSWORD", "MAVEN_GPG_PASSPHRASE", "GH_TOKEN"]]
    user, password = values[:2]
    if user and password:
        values.append(base64.b64encode(f"{user}:{password}".encode()).decode())
    for value in sorted(filter(None, values), key=len, reverse=True):
        line = line.replace(value, "***")
    return line


def upload(source, output, tag):
    preflight(source, tag)
    accepted = None
    # The release profile stops at uploaded; confirmation is a separate operation.
    with subprocess.Popen(["./mvnw", "-B", "-ntp", "-Prelease", "deploy"], cwd=source,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as process:
        for line in process.stdout:
            match = re.search(r"Uploaded bundle successfully,.*deploymentId: ([0-9a-fA-F-]{36})", line)
            if match:
                deployment_id = str(uuid.UUID(match.group(1)))
                if accepted and accepted != deployment_id:
                    raise ReleaseError("More than one upload was acknowledged; inspect the original run.")
                # Write the ID first, even if manifest construction subsequently fails.
                write_json(output / "accepted.json", {"deployment_id": deployment_id, "tag": tag,
                           "upload_run_id": os.environ["GITHUB_RUN_ID"]})
                accepted = deployment_id
                message = (f"Accepted Central deployment `{deployment_id}` for `{tag}` in upload run "
                           f"`{os.environ['GITHUB_RUN_ID']}`. Preserve its receipt; do not upload again.")
                print(message, flush=True)
                summary(message)
                record_receipt(source, output, tag, deployment_id)
            print(redact(line), end="", flush=True)
        code = process.wait()
    if code or not accepted:
        raise ReleaseError("Maven did not finish a recorded upload. Inspect this run before any further upload.")


def load_receipt(path, tag, run_id, source):
    receipt = json.loads(path.read_text())
    version = version_for(tag)
    if not run_id.isdigit():
        raise ReleaseError("The original upload run ID must be numeric.")
    if (receipt.get("schema") != 1 or receipt.get("tag") != tag
            or receipt.get("version") != version
            or receipt.get("repository") != os.environ["GITHUB_REPOSITORY"]
            or receipt.get("upload_run_id") != run_id
            or not re.fullmatch(r"[0-9a-f]{40}", receipt.get("source_commit", ""))
            or set(receipt.get("files", {})) != expected_files(version)
            or any(not re.fullmatch(r"[0-9a-f]{64}", value) for value in receipt["files"].values())):
        raise ReleaseError("Deployment receipt does not match the requested release and original upload run.")
    receipt["deployment_id"] = str(uuid.UUID(receipt["deployment_id"]))
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=source, text=True).strip()
    if receipt["source_commit"] != commit:
        raise ReleaseError("The requested tag no longer matches the accepted upload's source commit.")
    repository = receipt["repository"]
    with request(f"https://api.github.com/repos/{repository}/actions/runs/{run_id}",
                 authorization="Bearer " + os.environ["GH_TOKEN"]) as response:
        run = json.load(response)
    # GitHub can return either the workflow path or that path followed by @ref.
    workflow_path = run.get("path", "").partition("@")[0]
    if workflow_path != ".github/workflows/release.yml" or run.get("event") != "workflow_dispatch":
        raise ReleaseError("The receipt must come from an original Release workflow dispatch.")
    return receipt


def confirm(receipt, output, *, timeout=5400, interval=30):
    credentials = os.environ["CENTRAL_USERNAME"] + ":" + os.environ["CENTRAL_TOKEN"]
    authorization = "Bearer " + base64.b64encode(credentials.encode()).decode()
    url = PORTAL + "?" + urllib.parse.urlencode({"id": receipt["deployment_id"]})
    pending = dict(receipt["files"])
    deadline = time.monotonic() + timeout
    state = "UNKNOWN"
    while True:
        try:
            with request(url, method="POST", authorization=authorization) as response:
                status = json.load(response)
            if status.get("deploymentId") != receipt["deployment_id"]:
                raise ReleaseError("Central returned a different deployment ID.")
            state = status.get("deploymentState")
            if state == "FAILED":
                raise ReleaseError("Central rejected the accepted deployment. Inspect the Portal; do not re-upload.")
            if state not in {"PENDING", "VALIDATING", "VALIDATED", "PUBLISHING", "PUBLISHED"}:
                raise ReleaseError("Central returned an unknown deployment state.")
            if state == "PUBLISHED":
                expected = {f"pkg:maven/io.floci/{artifact}@{receipt['version']}" for artifact in MODULES}
                actual = {purl.split("?", 1)[0] for purl in status.get("purls", [])}
                if actual != expected:
                    raise ReleaseError("Published deployment coordinates do not match the accepted release.")
        except urllib.error.HTTPError as error:
            if error.code not in TRANSIENT_HTTP:
                raise ReleaseError(f"Central status returned HTTP {error.code}.") from None
        except (urllib.error.URLError, TimeoutError):
            pass
        for path in public_files(pending, deadline):
            del pending[path]
        result = {"deployment_id": receipt["deployment_id"], "tag": receipt["tag"],
                  "upload_run_id": receipt["upload_run_id"], "state": state,
                  "missing_files": sorted(pending), "confirmed": state == "PUBLISHED" and not pending}
        write_json(output / "confirmation.json", result)
        print(f"Central state: {state}; remaining public files: {len(pending)}", flush=True)
        if result["confirmed"]:
            summary(f"Confirmed `{receipt['tag']}`: Central is PUBLISHED and all signed bundle files match.")
            return 0
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            message = (f"Confirmation is still pending for accepted deployment `{receipt['deployment_id']}`. "
                       f"Resume Release confirmation with tag `{receipt['tag']}` and upload run "
                       f"`{receipt['upload_run_id']}`. Do not repeat the upload.")
            print(message)
            summary(message)
            return 2
        time.sleep(min(interval, remaining))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    publish = sub.add_parser("upload")
    publish.add_argument("--source", type=Path, required=True)
    publish.add_argument("--output", type=Path, required=True)
    publish.add_argument("--tag", required=True)
    resume = sub.add_parser("confirm")
    resume.add_argument("--receipt", type=Path, required=True)
    resume.add_argument("--output", type=Path, required=True)
    resume.add_argument("--tag", required=True)
    resume.add_argument("--upload-run-id", required=True)
    resume.add_argument("--source", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "upload":
            upload(args.source.resolve(), args.output.resolve(), args.tag)
            return 0
        receipt = load_receipt(args.receipt, args.tag, args.upload_run_id, args.source)
        return confirm(receipt, args.output)
    except (ReleaseError, ValueError, KeyError, OSError, zipfile.BadZipFile) as error:
        # Never include server bodies, headers, environment values or raw network exceptions.
        message = str(error) if isinstance(error, ReleaseError) else "Release operation could not read valid release data."
        print(message, file=sys.stderr)
        summary(message)
        return 1


if __name__ == "__main__":
    sys.exit(main())
