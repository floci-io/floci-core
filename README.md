# floci-core

The infrastructure the Floci emulators share, as one Quarkus extension:
[floci](https://github.com/floci-io/floci) (AWS), [floci-az](https://github.com/floci-io/floci-az) (Azure),
[floci-gcp](https://github.com/floci-io/floci-gcp) (Google Cloud) and [floci-oci](https://github.com/floci-io/floci-oci)
(Oracle Cloud).

Each emulator grew its own copy of the same storage, Docker, DNS, TLS and lifecycle code. floci-core holds one copy, so
a fix there reaches every cloud through a version bump. Wire protocols, auth, error mapping and each cloud's catalogs
stay in the emulators.

> **Status: early development.** Shared storage, identity, configuration, JSON setup and selected lifecycle and
> container helpers are in place. Remaining infrastructure moves from the emulators one area at a time.

## Modules

| Module | Artifact | What it is |
|---|---|---|
| `runtime` | `io.floci:floci-core` | The extension's runtime classes, package `io.floci.core` |
| `deployment` | `io.floci:floci-core-deployment` | Its build steps (bean registration, native-image registration) |
| `bom` | `io.floci:floci-bom` | The one BOM an emulator imports: Quarkus, Jackson 3, docker-java and BouncyCastle versions, and the floci-core artifacts |
| `build-tools` | `io.floci:floci-build-tools` | The Checkstyle rules every Floci repository uses |
| `integration-tests` | not published | An application built on floci-core, tested on the JVM and as a native image |

`io.floci:floci-core-test`, the test helpers the emulators share, is added with the first helper that moves in.

## Container commands

`io.floci.core.docker.ContainerExec` runs Docker exec commands with separate or merged output, a bounded wait,
and the command's exit status. Creation and inspection can use a control client while output uses a streaming
client. A timeout closes the attach stream and reports `timedOut`, leaving the command running in the container.

The `run` and `runMerged` entry points log output-write failures and continue capturing other frames.
`runCheckedOutput` and `runMergedCheckedOutput` instead report incomplete capture as `UncheckedIOException`
after completion; checked calls also accept an optional exec user and a per-command environment. Neither path
closes caller-owned output streams. An attach error propagates, and interruption preserves the interrupt flag.

## Docker retries and copies

`io.floci.core.docker.DockerRetry` retries an idempotent Docker call on a transient transport failure, with a
capped exponential backoff and an optional deadline across all attempts. A daemon rejection, an interruption, an
exhausted connection pool, a socket that is missing or may not be opened, and a certificate that fails validation
surface at once. An emulator marks
its own exceptions that must not be replayed, such as an open circuit breaker's, with `DockerRetry.NotRetryable`.

`io.floci.core.docker.RetryingTarCopier` copies bytes, files, streamed tars, symbolic links and host paths into a
container under that policy, rebuilding the archive for each attempt. A failed attempt's writer is interrupted
and waited for; if it is still running after five seconds the copy fails rather than start a second writer. When
the source fails first, the copy reports that failure, with the daemon's error suppressed, and does not retry.

## Host ports

`io.floci.core.docker.PortAllocator` hands out TCP host ports from a range and keeps them reserved until they are
released. A port is taken when the allocator reserved it, when a container on the Docker host publishes it, or when it
cannot be bound here. `allocateIfFree` asks for one port, and `allocateAndStart` moves on to the next while Docker
refuses the chosen one. A listener the emulator binds itself uses the `ForInProcessListener` methods, for which the ports
of the emulator's own container are free.

## Docker connections and SSH

`io.floci.core.docker.DockerConnectionResolver` resolves the Docker daemon endpoint and builds a
`DefaultDockerClientConfig` from `<prefix>.docker.docker-host`, `DOCKER_HOST`, the active Docker context
(`DOCKER_CONTEXT` or `config.json` under `docker-config-path` / `DOCKER_CONFIG` / `~/.docker`, including context TLS
material and `SkipTLSVerify`), Windows's default named pipe, and the Unix socket fallback.

An `ssh://` Docker host is refused at startup unless `<prefix>.docker.allow-ssh-host` is `true`, because each
connection starts `ssh <host> docker system dial-stdio` through `io.floci.core.docker.SshStdioSocket`.
`io.floci.core.docker.DockerHttpClients` creates an `ssh://` transport when needed and delegates every other scheme to
`ApacheDockerHttpClient`. `io.floci.core.docker.SshDockerEndpoint` resolves the remote host's address for published
container ports via `ssh -G` when the emulator runs natively.

## Embedded DNS

`io.floci.core.dns.DnsServer` is the UDP DNS server an emulator gives the containers it launches. It is not a bean and
listens only when told to: the emulator creates it at startup with a `DnsResolver` and its upstream resolvers, calls
`listenForContainers` with its own address, and passes `containerAddress()` to its containers. `listenForHost` serves
the host's own resolver on the loopback and refuses names the emulator does not hold.

The resolver decides what happens to each query: an answer, forwarding to chosen resolvers, or the upstreams.
`EmulatorNamesResolver` answers the emulator's own names with its IPv4 address and an IPv6 query for them with no data.
An emulator that holds zones or routes queries implements `DnsResolver` and leaves the rest to it. `DnsResponse`
writes the packet: records under their own names, the SOA of a negative answer, truncation and EDNS.

The pieces under it are usable alone. `DomainNames` matches a name
against the emulator's suffixes on a label boundary. `DnsPackets.readName` reads a name from a packet and stops at a
looping or truncated one. `DnsUpstreams` lists the resolvers to forward to: those of `/etc/resolv.conf`, or Docker's
own, then the configured fallbacks. `DnsForwarder` asks them in turn, waiting up to 1.5 seconds for each and 4.5 for
all of them, and drops a datagram that comes from elsewhere or does not answer the query.

## Config keys

Core reads one canonical name per setting and accepts each emulator's legacy names through an interceptor, using
shared aliases and the rows its identity supplies.
[`contract/config-keys/config-keys.md`](contract/config-keys/config-keys.md) maps every core key to the key each
emulator uses today; it is generated from the four emulators' `@ConfigMapping` interfaces, and
[its README](contract/config-keys/README.md) explains how to regenerate and check it.

## Using it in an emulator

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.floci</groupId>
            <artifactId>floci-bom</artifactId>
            <version>${floci-core.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>io.floci</groupId>
        <artifactId>floci-core</artifactId>
    </dependency>
</dependencies>
```

The dependency is one part of the integration. Each emulator also declares:

- Exactly one public, concrete implementation of
  [`EmulatorIdentity`](runtime/src/main/java/io/floci/core/identity/EmulatorIdentity.java), with a public no-argument
  constructor, listed in
  `META-INF/services/io.floci.core.identity.EmulatorIdentity`. It supplies the emulator's prefixes, init-hook roots,
  legacy configuration aliases and WAL dialect, and can be found before CDI starts.
- Exactly one root `@ConfigMapping` extending
  [`FlociCoreConfig`](runtime/src/main/java/io/floci/core/config/FlociCoreConfig.java). Keep the emulator's prefix,
  additional groups and differing defaults in that mapping. The extension exposes it as the shared injectable type.

The build fails when either declaration is missing or ambiguous. Cloud protocols and service-specific settings stay in
the emulator. Configuration aliases preserve old names; request/response JSON setup is separate from storage mappers.

Emulators pin an exact floci-core version and bump it like any other dependency, once their own tests pass with it.

## Versioning

floci-core has its own release schedule, independent of the emulators. Versions are `0.x` while the shared code moves
in, and `1.0.0` once all four emulators run on it. After that: minor for additions, patch for fixes (released at any
time), major for breaking API, on-disk format or config key changes.

### Publishing and confirming a release

Set a stable version in the POMs and tag that commit `vX.Y.Z`. The tag must include the upload-only release
configuration. Run **Release** from the default branch with that tag. It builds, tests, signs and uploads once;
`./mvnw -B -Prelease deploy` also stops after upload acknowledgement rather than waiting for publication.

Before Maven starts, public artifact availability checks retry transient repository failures up to six times,
with bounded exponential backoff. An existing artifact or an inconclusive check still prevents upload. These
retries apply only to read-only preflight probes, never to Maven deployment or an accepted upload.

The workflow saves the accepted deployment ID, original tag/commit, upload run ID and hashes of the signed bundle
files in the `central-deployment-vX.Y.Z` artifact. A separate confirmation job polls Central for up to 90 minutes
and checks all artifact and signature files on the public repository. Success requires both `PUBLISHED` and
matching files. Public files can appear while the Portal still reports `PUBLISHING`.

If confirmation times out, run **Release confirmation** with the original `tag` and `upload_run_id`. It downloads
that run's receipt and resumes status/repository checks without building, signing or uploading. Do not rerun the
upload job or dispatch another Release for an accepted deployment. Upload-job reruns, tags with an existing receipt
and versions already visible on Central are refused. The separate **Release deployment status** workflow remains
available for inspecting a deployment ID directly.

Receipts and confirmation progress are retained as workflow artifacts for 90 days; download the receipt for longer
retention. If the runner stops before the receipt artifact is saved, recover the accepted ID from the original logs
or Central Portal and inspect it before taking further action. A missing or expired receipt is not permission to
upload again. This workflow change does not retrofit receipts onto older releases.

The implementation uses Sonatype's documented [upload acknowledgement](https://central.sonatype.org/publish/publish-portal-maven/#waituntil)
and [deployment status API](https://central.sonatype.org/publish/publish-portal-api/#verify-status-of-the-deployment).

## Building

Java 25 and Docker:

```sh
./mvnw verify                          # build and run every test
./mvnw -N checkstyle:check             # root style rules
./mvnw verify -Pnative -pl integration-tests -am   # native image test (needs GraalVM or a container build)
```

## Starting memory stores from saved JSON

`<prefix>.storage.memory.load-on-start` defaults to `false`: memory stores start empty. After adopting a core release
containing this setting, an emulator can enable it with its normal configuration prefix:

| Emulator | Property | Environment variable |
|---|---|---|
| AWS | `floci.storage.memory.load-on-start` | `FLOCI_STORAGE_MEMORY_LOAD_ON_START` |
| Azure | `floci-az.storage.memory.load-on-start` | `FLOCI_AZ_STORAGE_MEMORY_LOAD_ON_START` |
| GCP | `floci-gcp.storage.memory.load-on-start` | `FLOCI_GCP_STORAGE_MEMORY_LOAD_ON_START` |
| OCI | `floci-oci.storage.memory.load-on-start` | `FLOCI_OCI_STORAGE_MEMORY_LOAD_ON_START` |

Set the value to `true` alongside `storage.mode=memory` and the desired `storage.persistent-path`. A memory store reads
its persistent/hybrid `<name>.json` file once when it opens. A missing file starts empty; an unreadable or invalid file
fails initialization. Runtime changes stay in memory, including after flush or shutdown, and the seed bytes remain
unchanged. Reset clears an open seeded store while preserving its seed for a fresh process or factory to load again.
WAL `<name>-snapshot.json` and `<name>.wal` files are not seed inputs. The flag affects memory stores, including services
whose mode is overridden to memory; it does not change persistent, hybrid or WAL storage behavior.

The generated configuration inventory describes the versions pinned by the emulators. It gains this key when those
emulators adopt the core release containing it; the pinned 0.3.0 source inventory remains unchanged.

## Releasing storage ownership

`StorageFactory.shutdownAll()` performs the graceful final flush, runs registered shutdown callbacks, and releases the data directory. `releaseDataDirectory()` skips the final write: it stops background workers, closes their files, and fences the built-in disk stores before unlocking. Retained persistent, hybrid and WAL handles cannot write to a newly opened store's files. Puts, batches, loads and checkpoints reject the released handle; best-effort deletes and clears can still change memory, while flushes write nothing.

A registered file-backed backend implements `StorageWorkers` to provide the same no-final-write stop, file closure and write fencing. When a registered backend has only a graceful shutdown callback, the factory retains its directory lock and callback until `shutdownAll()` completes that cleanup. A failed callback remains available for retry, including callbacks belonging to a backend with workers. A deferred legacy release leaves stores live while the lock is retained, so the later graceful shutdown can still perform its final flush. Once shutdown or worker stopping has begun, reopening stores is explicitly rejected until cleanup completes. `workersStopped()` conservatively reports false while such cleanup is pending. A failed load retains cleanup ownership too. This prevents an unknown writer from outliving the directory lock.

## Resetting storage

`StorageFactory.clearAll()` clears registered stores. For an emulator-wide reset, use
`clearAll(Set<Path> preservedPaths)` to also delete unopened JSON stores and WAL files under the data directory.
The reset keeps `tls/` and its certificate metadata. Preserve any other non-service directory. Stop service
writers before reset and restore bootstrap state afterward. Live backends clear their own files. The reset
unlinks matching symbolic links without following their targets.

Each emulator must use its own data directory. Before clearing stores, the reset checks the directory for
another emulator's `.floci.lock` or `.floci-<name>.lock` file and refuses to run if it finds one, even if the
other emulator has stopped. Directories and symlinks to directories do not count as lock files.
Call `StorageFactory.checkResetAllowed()` before stopping containers or service writers to catch the same
`StorageException` before teardown. The check does not acquire a lock or reserve the directory.
`clearAll(Set<Path>)` checks again before clearing, but cannot prevent another emulator from starting during reset.

## License

[MIT](LICENSE)

### WAL removal recovery

A failed append can leave a WAL uncertain and block later writes. A subsequent removal remains
in memory until it can be saved. Checkpoint (including `deleteDurably`) and background compaction
can now recover pending removals: they preserve the uncertain log as a sibling
`<name>.wal.recovery-<id>` file and atomically replace the active log with the published memory
state before writing a snapshot. Failed puts that were never published are excluded. The
replacement uses existing version-1 mixed-batch records, so replay is correct even if the process
stops before snapshot compaction. No pending removal means the uncertain log remains untouched.

Retries of the same failed-log episode reuse its completed archive instead of copying it again.
Retained recovery logs are diagnostic archives, not replay inputs. They can contain old values;
operators should handle them like the original data and remove them according to their retention
policy. A failed recovery leaves writes blocked and checkpoint reports the failure; retry after
resolving the underlying storage problem. This follows checkpoint's existing process-crash
guarantee and does not add a power-loss guarantee.
