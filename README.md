# floci-core

The infrastructure the Floci emulators share, as one Quarkus extension:
[floci](https://github.com/floci-io/floci) (AWS), [floci-az](https://github.com/floci-io/floci-az) (Azure),
[floci-gcp](https://github.com/floci-io/floci-gcp) (Google Cloud) and [floci-oci](https://github.com/floci-io/floci-oci)
(Oracle Cloud).

Each emulator grew its own copy of the same storage, Docker, DNS, TLS and lifecycle code. floci-core holds one copy, so
a fix there reaches every cloud through a version bump. Wire protocols, auth, error mapping and each cloud's catalogs
stay in the emulators.

> **Status: bootstrap.** The extension skeleton, BOM and build rules are in place; the shared classes move in from the
> emulators one area at a time, starting with storage. Nothing is published yet.

## Modules

| Module | Artifact | What it is |
|---|---|---|
| `runtime` | `io.floci:floci-core` | The extension's runtime classes, package `io.floci.core` |
| `deployment` | `io.floci:floci-core-deployment` | Its build steps (bean registration, native-image registration) |
| `bom` | `io.floci:floci-bom` | The one BOM an emulator imports: Quarkus, Jackson 3, docker-java and BouncyCastle versions, and the floci-core artifacts |
| `build-tools` | `io.floci:floci-build-tools` | The Checkstyle rules every Floci repository uses |
| `integration-tests` | not published | An application built on floci-core, tested on the JVM and as a native image |

`io.floci:floci-core-test`, the test helpers the emulators share, is added with the first helper that moves in.

## Config keys

Core reads one canonical name per setting and is to accept each emulator's current keys through an interceptor.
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

Emulators pin an exact floci-core version and bump it like any other dependency, once their own tests pass with it.

## Versioning

floci-core has its own release schedule, independent of the emulators. Versions are `0.x` while the shared code moves
in, and `1.0.0` once all four emulators run on it. After that: minor for additions, patch for fixes (released at any
time), major for breaking API, on-disk format or config key changes.

## Building

Java 25 and Docker:

```sh
./mvnw verify                          # build and run every test
./mvnw checkstyle:check                # style rules
./mvnw verify -Pnative -pl integration-tests -am   # native image test (needs GraalVM or a container build)
```

## Resetting storage

`StorageFactory.clearAll()` clears registered stores. For an emulator-wide reset, use
`clearAll(Set<Path> preservedPaths)` to also delete unopened JSON stores and WAL files under the data directory.
The reset keeps `tls/` and its certificate metadata. Preserve any other non-service directory. Stop service
writers before reset and restore bootstrap state afterward. Live backends clear their own files. The reset
unlinks matching symbolic links without following their targets.

Each emulator must use its own data directory. Before clearing stores, the reset checks the directory for
another emulator's `.floci.lock` or `.floci-<name>.lock` file and refuses to run if it finds one, even if the
other emulator has stopped. Directories and symlinks to directories do not count as lock files. This check
does not prevent another emulator from starting during the reset.

## License

[MIT](LICENSE)
