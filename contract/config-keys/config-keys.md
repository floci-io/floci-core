# Current shared configuration inventory

This inventory describes the merged emulator mappings and the exact published core version each consumes. The generator reads immutable Git revisions, including inherited core configuration interfaces and emulator-specific overrides. It does not infer values from whichever branch is checked out.

Every key is relative to `floci` (AWS), `floci-az`, `floci-gcp` or `floci-oci`. Cells show declared defaults and any bundled YAML override. An empty cell means that emulator declares no matching setting. The `*` segment represents a map key or the collapsed named per-service groups; detailed environment spellings and sources are in [core-relevant.md](core-relevant.md).

The table includes emulator-owned members of the same configuration groups; membership in this inventory does not mean the implementation moved into core. Core's inherited source paths are marked in the detailed dumps. For example, AWS retains `protocols.max-request-size`; it has not been renamed to the root key by this inventory.

[legacy-keys.md](legacy-keys.md) lists the accepted aliases and unit conversions separately. Canonical settings win at equal source priority. A higher-priority legacy value can still override a lower-priority bundled default. Wildcard environment variables for dashed map keys require a matching property name from another source because the environment spelling alone is ambiguous.

The generated section is maintained by `generate.py`; do not edit it by hand. See [README.md](README.md) for regeneration and verification.

<!-- BEGIN GENERATED: python3 -I generate.py -->

Keys per emulator on `origin/main`: aws 842, az 265, gcp 132, oci 141. Rows: 125 current key.

### Base and edge

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `base-url`<br>*current key* | `base-url` = `http://localhost:4566` | `base-url` = `http://localhost:4577` | `base-url` = `http://localhost:4588` | `base-url` = `http://localhost:4599` | Defaults differ. |
| `hostname`<br>*current key* | `hostname` = none | `hostname` = none | `hostname` = none | `hostname` = none |  |
| `max-request-size`<br>*current key* |  |  | `max-request-size` = `512` | `max-request-size` = `2048` | Defaults differ. |
| `port`<br>*current key* | `port` = `4566` | `port` = `4577` | `port` = `4588` | `port` = `4599` | Defaults differ. |

### dns

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `dns.bridge-listener-enabled`<br>*current key* | `dns.bridge-listener-enabled` = `true` |  |  |  |  |
| `dns.container-fallback-enabled`<br>*current key* | `dns.container-fallback-enabled` = `true` | `dns.container-fallback-enabled` = `true` | `dns.container-fallback-enabled` = `true` | `dns.container-fallback-enabled` = `true` |  |
| `dns.container-fallback-servers`<br>*current key* | `dns.container-fallback-servers` = `8.8.8.8,8.8.4.4` | `dns.container-fallback-servers` = `8.8.8.8,8.8.4.4` | `dns.container-fallback-servers` = `8.8.8.8,8.8.4.4` | `dns.container-fallback-servers` = `8.8.8.8,8.8.4.4` |  |
| `dns.extra-suffixes`<br>*current key* | `dns.extra-suffixes` = none | `dns.extra-suffixes` = none | `dns.extra-suffixes` = none | `dns.extra-suffixes` = none |  |
| `dns.host-port`<br>*current key* | `dns.host-port` = none |  |  | `dns.host-port` = none |  |
| `dns.spoof-aws-endpoints`<br>*current key* | `dns.spoof-aws-endpoints` = `false` |  |  |  |  |

### docker

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `docker.allow-ssh-host`<br>*current key* | `docker.allow-ssh-host` = `false` |  |  |  |  |
| `docker.api-timeout`<br>*current key* | `docker.api-timeout` = `PT5M` (yml `300s`) | `docker.api-timeout` = `PT5M` | `docker.api-timeout` = `PT30S` (yml `30s`) | `docker.api-timeout` = `PT5M` | Defaults differ. Duration; AWS keeps api-timeout-seconds as a seconds-to-duration alias. Docker transport validation and retry budgets remain emulator-owned. |
| `docker.breaker-failure-threshold`<br>*current key* | `docker.breaker-failure-threshold` = `3` |  |  |  |  |
| `docker.breaker-probe-interval-seconds`<br>*current key* | `docker.breaker-probe-interval-seconds` = `5` |  |  |  |  |
| `docker.connect-timeout`<br>*current key* | `docker.connect-timeout` = `30s` |  |  |  |  |
| `docker.connection-request-timeout-seconds`<br>*current key* | `docker.connection-request-timeout-seconds` = `30` |  |  |  |  |
| `docker.docker-config-path`<br>*current key* | `docker.docker-config-path` = none | `docker.docker-config-path` = none | `docker.docker-config-path` = none | `docker.docker-config-path` = none |  |
| `docker.docker-host`<br>*current key* | `docker.docker-host` = `unix:///var/run/docker.sock` | `docker.docker-host` = `unix:///var/run/docker.sock` | `docker.docker-host` = `unix:///var/run/docker.sock` | `docker.docker-host` = `unix:///var/run/docker.sock` |  |
| `docker.endpoint-mode`<br>*current key* |  | `docker.endpoint-mode` = `auto` |  | `docker.endpoint-mode` = `auto` |  |
| `docker.events-exit-detection`<br>*current key* | `docker.events-exit-detection` = `false` |  |  |  |  |
| `docker.extra-labels[*].key`<br>*current key* | `docker.extra-labels[*].key` = none |  |  |  |  |
| `docker.extra-labels[*].value`<br>*current key* | `docker.extra-labels[*].value` = none |  |  |  |  |
| `docker.host-override`<br>*current key* | `docker.host-override` = none | `docker.host-override` = none | `docker.host-override` = none | `docker.host-override` = none | Canonical override; AWS's former Lambda key and Azure's Functions key remain aliases. |
| `docker.image-pull-timeout-seconds`<br>*current key* | `docker.image-pull-timeout-seconds` = `300` |  |  | `docker.image-pull-timeout-seconds` = `300` |  |
| `docker.image-registry-base`<br>*current key* | `docker.image-registry-base` = none |  | `docker.image-registry-base` = none | `docker.image-registry-base` = none |  |
| `docker.log-driver-host`<br>*current key* | `docker.log-driver-host` = none |  |  |  |  |
| `docker.log-driver-mode`<br>*current key* | `docker.log-driver-mode` = `false` |  |  |  |  |
| `docker.log-driver-port`<br>*current key* | `docker.log-driver-port` = `12201` |  |  |  |  |
| `docker.log-max-file`<br>*current key* | `docker.log-max-file` = `3` | `docker.log-max-file` = `3` | `docker.log-max-file` = `3` | `docker.log-max-file` = `3` |  |
| `docker.log-max-size`<br>*current key* | `docker.log-max-size` = `10m` | `docker.log-max-size` = `10m` | `docker.log-max-size` = `10m` | `docker.log-max-size` = `10m` |  |
| `docker.log-poll-interval-millis`<br>*current key* | `docker.log-poll-interval-millis` = `1000` |  |  |  |  |
| `docker.max-concurrent-launches`<br>*current key* | `docker.max-concurrent-launches` = `0` |  |  |  |  |
| `docker.max-connections`<br>*current key* | `docker.max-connections` = `1024` |  |  |  |  |
| `docker.network`<br>*current key* | `docker.network` = none | `docker.network` = none | `docker.network` = none | `docker.network` = none | Shared sidecar network. services.docker-network remains a deprecated alias; per-service network overrides stay emulator-owned. |
| `docker.pool-gauge-interval-seconds`<br>*current key* | `docker.pool-gauge-interval-seconds` = `60` |  |  |  |  |
| `docker.publish-loopback`<br>*current key* |  | `docker.publish-loopback` = `false` |  |  |  |
| `docker.published-port-bind-address`<br>*current key* | `docker.published-port-bind-address` = none |  |  |  |  |
| `docker.registry-credentials[*].password`<br>*current key* | `docker.registry-credentials[*].password` = none | `docker.registry-credentials[*].password` = none | `docker.registry-credentials[*].password` = none | `docker.registry-credentials[*].password` = none |  |
| `docker.registry-credentials[*].server`<br>*current key* | `docker.registry-credentials[*].server` = none | `docker.registry-credentials[*].server` = none | `docker.registry-credentials[*].server` = none | `docker.registry-credentials[*].server` = none |  |
| `docker.registry-credentials[*].username`<br>*current key* | `docker.registry-credentials[*].username` = none | `docker.registry-credentials[*].username` = none | `docker.registry-credentials[*].username` = none | `docker.registry-credentials[*].username` = none |  |
| `docker.resource-namespace`<br>*current key* | `docker.resource-namespace` = none | `docker.resource-namespace` = none | `docker.resource-namespace` = none | `docker.resource-namespace` = none |  |
| `docker.service-max-containers.*`<br>*current key* | `docker.service-max-containers.*` = none |  |  |  |  |
| `docker.streaming-max-connections`<br>*current key* | `docker.streaming-max-connections` = `3072` |  |  |  |  |

### init-hooks

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `init-hooks.dir`<br>*current key* | `init-hooks.dir` = none (yml `/etc/floci/init`) | `init-hooks.dir` = none | `init-hooks.dir` = none | `init-hooks.dir` = none | An unset directory uses the emulator identity's default root; only AWS also searches the LocalStack compatibility root. |
| `init-hooks.shell-executable`<br>*current key* | `init-hooks.shell-executable` = `/bin/sh` | `init-hooks.shell-executable` = `/bin/sh` | `init-hooks.shell-executable` = `/bin/sh` | `init-hooks.shell-executable` = `/bin/sh` |  |
| `init-hooks.shutdown-grace-period-seconds`<br>*current key* | `init-hooks.shutdown-grace-period-seconds` = `2` | `init-hooks.shutdown-grace-period-seconds` = `2` | `init-hooks.shutdown-grace-period-seconds` = `2` | `init-hooks.shutdown-grace-period-seconds` = `2` |  |
| `init-hooks.timeout-seconds`<br>*current key* | `init-hooks.timeout-seconds` = `30` | `init-hooks.timeout-seconds` = `30` | `init-hooks.timeout-seconds` = `30` | `init-hooks.timeout-seconds` = `30` |  |

### jackson

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `jackson.max-string-length`<br>*current key* | `jackson.max-string-length` = `100000000` | `jackson.max-string-length` = `100000000` (yml `536870912`) | `jackson.max-string-length` = `100000000` | `jackson.max-string-length` = `100000000` | Jackson string-length limit (not the HTTP request-body size). 100,000,000 by default; Azure overrides it to 536,870,912. Used by the Quarkus-managed mapper and configured large-payload builders, not every standalone mapper. AWS ordinary mapper builders retain 20,000,000. Changing configuration after a mapper is built does not rebuild it. |

### protocols

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `protocols.max-request-size`<br>*current key* | `protocols.max-request-size` = `2048` |  |  |  |  |

### request-log

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `request-log.enabled`<br>*current key* | `request-log.enabled` = `false` |  |  |  |  |
| `request-log.file`<br>*current key* | `request-log.file` = none |  |  |  |  |

### security

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `security.allow-private-jwt-targets`<br>*current key* | `security.allow-private-jwt-targets` = `false` |  |  |  |  |
| `security.allow-unsafe-network-exposure`<br>*current key* | `security.allow-unsafe-network-exposure` = `false` |  |  |  |  |
| `security.cors-allow-private-network`<br>*current key* | `security.cors-allow-private-network` = `false` |  |  | `security.cors-allow-private-network` = `false` |  |
| `security.disable-cors-headers`<br>*current key* | `security.disable-cors-headers` = `false` |  |  | `security.disable-cors-headers` = `false` |  |
| `security.extra-cors-allowed-headers`<br>*current key* | `security.extra-cors-allowed-headers` = none (yml `${EXTRA_CORS_ALLOWED_HEADERS:}`) |  |  | `security.extra-cors-allowed-headers` = none | aws also reads env `EXTRA_CORS_ALLOWED_HEADERS` through `application.yml`. |
| `security.extra-cors-allowed-origins`<br>*current key* | `security.extra-cors-allowed-origins` = none (yml `${EXTRA_CORS_ALLOWED_ORIGINS:}`) |  |  | `security.extra-cors-allowed-origins` = none | aws also reads env `EXTRA_CORS_ALLOWED_ORIGINS` through `application.yml`. |
| `security.extra-cors-expose-headers`<br>*current key* | `security.extra-cors-expose-headers` = none (yml `${EXTRA_CORS_EXPOSE_HEADERS:}`) |  |  | `security.extra-cors-expose-headers` = none | aws also reads env `EXTRA_CORS_EXPOSE_HEADERS` through `application.yml`. |

### storage

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `storage.efs.init-image`<br>*current key* | `storage.efs.init-image` = `busybox:stable` |  |  |  |  |
| `storage.efs.mount-group-add`<br>*current key* | `storage.efs.mount-group-add` = none |  |  |  |  |
| `storage.efs.mount-user`<br>*current key* | `storage.efs.mount-user` = none |  |  |  |  |
| `storage.efs.owner-gid`<br>*current key* | `storage.efs.owner-gid` = none |  |  |  |  |
| `storage.efs.owner-uid`<br>*current key* | `storage.efs.owner-uid` = none |  |  |  |  |
| `storage.efs.root-permissions`<br>*current key* | `storage.efs.root-permissions` = none |  |  |  |  |
| `storage.host-persistent-path`<br>*current key* | `storage.host-persistent-path` = `${floci.storage.persistent-path}` (yml `./data`) | `storage.host-persistent-path` = `${floci-az.storage.persistent-path}` (yml `./data`) | `storage.host-persistent-path` = `./data` | `storage.host-persistent-path` = `${floci-oci.storage.persistent-path}` (yml `./data`) |  |
| `storage.hybrid.flush-interval`<br>*current key* | `storage.hybrid.flush-interval` = `PT5S` | `storage.hybrid.flush-interval` = `PT5S` (yml `5s`) | `storage.hybrid.flush-interval` = `PT5S` | `storage.hybrid.flush-interval` = `PT5S` | Defaults differ. Shared fallback Duration for stores without a per-service interval. AWS always supplies a per-service interval (5000 ms fallback), so this global value does not change AWS store timing. Azure also accepts storage.hybrid.flush-interval-ms. |
| `storage.mode`<br>*current key* | `storage.mode` = `memory` | `storage.mode` = `memory` | `storage.mode` = `memory` | `storage.mode` = `memory` |  |
| `storage.persistent-path`<br>*current key* | `storage.persistent-path` = `./data` | `storage.persistent-path` = `./data` | `storage.persistent-path` = `./data` | `storage.persistent-path` = `./data` |  |
| `storage.prune-volumes-on-delete`<br>*current key* | `storage.prune-volumes-on-delete` = `false` | `storage.prune-volumes-on-delete` = `false` | `storage.prune-volumes-on-delete` = `false` | `storage.prune-volumes-on-delete` = `false` |  |
| `storage.services.*.flush-interval`<br>*current key* |  | `storage.services.*.flush-interval` (15 keys) = `PT5S` |  | `storage.services.*.flush-interval` = `PT5S` | Defaults differ. Per-service Duration overrides stay in each emulator. The former millisecond keys remain conversion aliases where declared. |
| `storage.services.*.mode`<br>*current key* | `storage.services.*.mode` (49 keys) = none | `storage.services.*.mode` (15 keys) = none |  | `storage.services.*.mode` = none | Defaults differ. |
| `storage.services.acm.flush-interval-ms`<br>*current key* | `storage.services.acm.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.appconfig.flush-interval-ms`<br>*current key* | `storage.services.appconfig.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.appconfigdata.flush-interval-ms`<br>*current key* | `storage.services.appconfigdata.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.appsync.flush-interval-ms`<br>*current key* | `storage.services.appsync.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.aps.flush-interval-ms`<br>*current key* | `storage.services.aps.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.backup.flush-interval-ms`<br>*current key* | `storage.services.backup.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.batch.flush-interval-ms`<br>*current key* | `storage.services.batch.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.cloudtrail.flush-interval-ms`<br>*current key* | `storage.services.cloudtrail.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.cloudwatchlogs.flush-interval-ms`<br>*current key* | `storage.services.cloudwatchlogs.flush-interval-ms` = `15000` |  |  |  |  |
| `storage.services.cloudwatchmetrics.flush-interval-ms`<br>*current key* | `storage.services.cloudwatchmetrics.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.codebuild.flush-interval-ms`<br>*current key* | `storage.services.codebuild.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.codedeploy.flush-interval-ms`<br>*current key* | `storage.services.codedeploy.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.codepipeline.flush-interval-ms`<br>*current key* | `storage.services.codepipeline.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.config.flush-interval-ms`<br>*current key* | `storage.services.config.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.controltower.flush-interval-ms`<br>*current key* | `storage.services.controltower.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.dynamodb.flush-interval-ms`<br>*current key* | `storage.services.dynamodb.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.dynamodb.item-layout`<br>*current key* | `storage.services.dynamodb.item-layout` = `single-file` |  |  |  |  |
| `storage.services.dynamodb.item-shards`<br>*current key* | `storage.services.dynamodb.item-shards` = `1` |  |  |  |  |
| `storage.services.ecs.flush-interval-ms`<br>*current key* | `storage.services.ecs.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.efs.flush-interval-ms`<br>*current key* | `storage.services.efs.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.elasticache.flush-interval-ms`<br>*current key* | `storage.services.elasticache.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.elasticbeanstalk.flush-interval-ms`<br>*current key* | `storage.services.elasticbeanstalk.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.emrcontainers.flush-interval-ms`<br>*current key* | `storage.services.emrcontainers.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.emrserverless.flush-interval-ms`<br>*current key* | `storage.services.emrserverless.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.fis.flush-interval-ms`<br>*current key* | `storage.services.fis.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.guardduty.flush-interval-ms`<br>*current key* | `storage.services.guardduty.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.lakeformation.flush-interval-ms`<br>*current key* | `storage.services.lakeformation.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.lambda.flush-interval-ms`<br>*current key* | `storage.services.lambda.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.lightsail.flush-interval-ms`<br>*current key* | `storage.services.lightsail.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.memorydb.flush-interval-ms`<br>*current key* | `storage.services.memorydb.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.opensearch.flush-interval-ms`<br>*current key* | `storage.services.opensearch.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.paymentcryptography.flush-interval-ms`<br>*current key* | `storage.services.paymentcryptography.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.rekognition.flush-interval-ms`<br>*current key* | `storage.services.rekognition.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.resource-groups.flush-interval-ms`<br>*current key* | `storage.services.resource-groups.flush-interval-ms` = `5000` (yml `${FLOCI_STORAGE_SERVICES_RESOURCE_GROUPS_FLUSH_INTERVAL_MS:5000}`) |  |  |  |  |
| `storage.services.resourceexplorer2.flush-interval-ms`<br>*current key* | `storage.services.resourceexplorer2.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.rum.flush-interval-ms`<br>*current key* | `storage.services.rum.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.s3tables.flush-interval-ms`<br>*current key* | `storage.services.s3tables.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.s3vectors.flush-interval-ms`<br>*current key* | `storage.services.s3vectors.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.sagemaker.flush-interval-ms`<br>*current key* | `storage.services.sagemaker.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.secretsmanager.flush-interval-ms`<br>*current key* | `storage.services.secretsmanager.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.sns.flush-interval-ms`<br>*current key* | `storage.services.sns.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.ssm.flush-interval-ms`<br>*current key* | `storage.services.ssm.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.tagging.flush-interval-ms`<br>*current key* | `storage.services.tagging.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.services.transcribe.flush-interval-ms`<br>*current key* | `storage.services.transcribe.flush-interval-ms` = `5000` |  |  |  |  |
| `storage.wal.compaction-interval-ms`<br>*current key* | `storage.wal.compaction-interval-ms` = `30000` | `storage.wal.compaction-interval-ms` = `30000` | `storage.wal.compaction-interval-ms` = `30000` | `storage.wal.compaction-interval-ms` = `30000` |  |

### tls

| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |
|---|---|---|---|---|---|
| `tls.ca-cert-path`<br>*current key* |  | `tls.ca-cert-path` = none |  |  |  |
| `tls.ca-key-path`<br>*current key* |  | `tls.ca-key-path` = none |  |  |  |
| `tls.cert-path`<br>*current key* | `tls.cert-path` = none | `tls.cert-path` = none | `tls.cert-path` = none | `tls.cert-path` = none |  |
| `tls.enabled`<br>*current key* | `tls.enabled` = `false` | `tls.enabled` = `false` | `tls.enabled` = `false` | `tls.enabled` = `false` |  |
| `tls.extra-ca-path`<br>*current key* | `tls.extra-ca-path` = none |  |  |  |  |
| `tls.https-port`<br>*current key* | `tls.https-port` = `443` | `tls.https-port` = `443` | `tls.https-port` = `443` | `tls.https-port` = `443` | Canonical public HTTPS port; AWS still accepts tls.aws-https-port. |
| `tls.key-path`<br>*current key* | `tls.key-path` = none | `tls.key-path` = none | `tls.key-path` = none | `tls.key-path` = none |  |
| `tls.public-hosts`<br>*current key* |  | `tls.public-hosts` = `false` |  |  |  |
| `tls.self-signed`<br>*current key* | `tls.self-signed` = `true` | `tls.self-signed` = `true` | `tls.self-signed` = `true` | `tls.self-signed` = `true` |  |

### Core-group keys not in the table

None. Every key in the core groups of the four dumps is mapped above.

<!-- END GENERATED -->

## Historical design decisions

The pre-adoption inventory and December 2026 key-review decisions are preserved in [the pre-adoption revision](https://github.com/floci-io/floci-core/blob/46d62e7/contract/config-keys/config-keys.md). They explain the migration but are not the current configuration contract. The table and alias inventory above describe the implemented mappings.
