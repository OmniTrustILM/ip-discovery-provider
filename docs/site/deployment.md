---
sidebar_position: 2
---

# Deployment

The connector is one container backed by a PostgreSQL database. Discovery v2 keeps no state in the
connector, so several replicas can share one database and serve the same discoveries.

Image: `hub.omnitrustregistry.com/ilm/ip-discovery-provider`, public, listening on port 8080,
running as uid 10001 on a read-only root filesystem with a small in-memory `/tmp`. The image keeps
its historical name; the connector is `network-discovery-provider`.

Before either path below, prepare:

- a PostgreSQL database and a user that may create a schema in it;
- outbound TCP from the connector's namespace to the hosts and ports you intend to scan.

## With the ILM operator (recommended)

The ILM operator renders the Deployment, Service and ServiceAccount from one `Connector` resource
and registers the connector with ILM Core once it runs.

1. Create the Secret `network-discovery-provider-secret` with the database credentials under the
   keys `username` and `password`, in the target namespace:

   ```bash
   kubectl -n <NAMESPACE> create secret generic network-discovery-provider-secret \
     --from-literal=username=<DB_USERNAME> --from-literal=password=<DB_PASSWORD>
   ```

2. Copy the sample `deploy/operator/network-discovery-provider.connector.yaml` from the repository
   and replace its placeholders: the namespace, the image tag, the JDBC URL and the Core API URL.
3. Apply it and wait for the resource to report `Running`:

   ```bash
   kubectl apply -f network-discovery-provider.connector.yaml
   kubectl -n <NAMESPACE> get connector network-discovery-provider
   ```

4. Core registers the connector in the state waiting for approval. An administrator approves it in
   ILM before a discovery can use it. If a v1 registration already holds the name
   `Network-Discovery-Provider`, set another name in `spec.registration.name`; Core refuses a
   second connector with the same name.

The operator registers the v2 generation only. The deprecated v1 Discovery Provider is registered by
hand if something still needs it; see
[Integration guide](integration-guide.md#registering-the-connector).

The operator renders a NetworkPolicy for the connector. It restricts inbound traffic only: it admits
traffic to the Service port from every pod in the connector's namespace and from the operator's
pods, which check the connector's health, and drops all other inbound traffic. Outbound traffic to
the scanned targets is not restricted. The connector's API is unauthenticated, so only ILM Core
should reach it:

- Run the connector in Core's namespace, or, if Core runs in another namespace, add a NetworkPolicy
  of your own that admits Core's pods to port 8080. NetworkPolicies add up, so the generated one
  stays in place.
- To replace the generated policy with a narrower one, set `spec.networkPolicy.enabled: false` in
  the `Connector` and apply your own, admitting Core and the operator's pods.
- Do not add a policy that restricts egress unless it admits every target you intend to scan, and
  the database.

The operator does not deregister the connector when the resource is deleted; remove the
registrations in ILM by hand. `deploy/operator/README.md` in the repository has the full procedure
and the placeholders.

## With Helm

The chart is published to `oci://hub.omnitrustregistry.com/ilm-helm/network-discovery-provider`.

```bash
kubectl -n ilm create secret generic ndp-database \
  --from-literal=username=<DB_USERNAME> --from-literal=password=<DB_PASSWORD>

helm show values --version <CHART_VERSION> oci://hub.omnitrustregistry.com/ilm-helm/network-discovery-provider > values.yaml
helm install --namespace ilm --version <CHART_VERSION> -f values.yaml \
  --set database.host=<DB_HOST> --set database.name=<DB_NAME> \
  --set global.database.pgBouncer.enabled=false \
  --set existingSecret=ndp-database \
  <RELEASE> oci://hub.omnitrustregistry.com/ilm-helm/network-discovery-provider
helm test --namespace ilm <RELEASE>
```

`<RELEASE>` is the Helm release name of your choice, for example `ilm-network-discovery-provider`.

Pass `--version` with the chart version to install. Without it, Helm takes the highest version
that is not a pre-release, which until 1.8.0 is released is the earlier `1.7.0` chart.
`--version 0.0.0` selects the latest development build.

A development chart (`0.0.0` or `-develop`) defaults to the image of a release that may not exist
yet. Add `--set image.tag=develop-latest --set image.pullPolicy=Always` to run the latest
development image with it.

Database settings:

- The chart builds `JDBC_URL` from `database.host`, `database.port` and `database.name`
  (or the same keys under `global.database`). With `global.database.pgBouncer.enabled`, the
  default, it connects through PgBouncer at `pg-bouncer-service:5432` instead, as in the ILM
  platform chart; turn it off to connect to the database directly.
- `existingSecret` names a Secret with the keys `username` and `password`. Left empty, the chart
  creates `network-discovery-provider-secret` from `database.username` and `database.password`,
  which Helm then stores in its release history; prefer `existingSecret`.
- The connector reads the credentials when it starts. After changing them in the Secret, restart it
  with `kubectl -n ilm rollout restart deployment network-discovery-provider-deployment`.

The chart does not register the connector. Add it in ILM as a v2 connector with the URL of its
Service, `http://network-discovery-provider-service.ilm.svc.cluster.local:8080`, and
authentication type none; see [Integration guide](integration-guide.md#registering-the-connector).

Within the ILM platform chart, the connector is the `networkDiscoveryProvider` dependency, off by
default. The platform chart registers it as a v2 connector only, under the name
`Network-Discovery-Provider`. A v1 registration that an earlier platform chart created stays as it
is.

The chart creates no NetworkPolicy, so every pod in the cluster can reach the unauthenticated
connector API. Add a NetworkPolicy that admits only ILM Core's pods to port 8080 of the pods
labelled `app.kubernetes.io/name: network-discovery-provider`, and leave egress open to the
targets you scan.

`deploy/charts/network-discovery-provider/README.md` in the repository lists every chart value and
covers upgrade and uninstall.

## Configuration reference

The connector reads its configuration from the environment.

<!-- ilm:parameters -->
| Variable | Default | Chart value | Meaning |
|---|---|---|---|
| `JDBC_URL` | none, required | `database.*` | JDBC URL of the PostgreSQL database, for example `jdbc:postgresql://postgres:5432/ilmdb?characterEncoding=UTF-8`. |
| `JDBC_USERNAME` | none, required | `existingSecret`, key `username` | Database user. Read from a Secret. |
| `JDBC_PASSWORD` | none, required | `existingSecret`, key `password` | Database password. Read from a Secret. |
| `DB_SCHEMA` | `network` | `additionalEnv.variables` | Database schema the connector creates and uses. |
| `PORT` | `8080` | `service.port` | Port the connector listens on. Keep it equal to the Service port. |
| `JAVA_OPTS` | empty | `javaOpts` | Options passed to the Java virtual machine, for example `-Xmx768m`. See [Java runtime](#java-runtime). |
| `DISCOVERY_PROBE_CONNECT_TIMEOUT_MS` | `500` | `discovery.probe.connectTimeoutMs`, `300` in the chart | Milliseconds to wait for the TCP connection to a scanned target. |
| `DISCOVERY_PROBE_READ_TIMEOUT_MS` | `2000` | `additionalEnv.variables` | Milliseconds to wait between reads during the TLS handshake with a target. |
| `DISCOVERY_PROBE_TOTAL_TIMEOUT_MS` | `10000` | `additionalEnv.variables` | Milliseconds a single probe may take in total. |
| `DISCOVERY_SLICE_SCAN_BUDGET_MS` | `8000` | `additionalEnv.variables` | Milliseconds one Discovery v2 results call keeps starting probes. |
| `DISCOVERY_SLICE_MAX_CONCURRENT` | `32` | `additionalEnv.variables` | Discovery v2 results calls one instance scans at once. |
| `DISCOVERY_SLICE_MAX_PROBES_IN_FLIGHT` | `2000` | `additionalEnv.variables` | Probes one instance runs at once across all its results calls. |
| `DISCOVERY_SLICE_MAX_ABANDONED_PROBES` | `256` | `additionalEnv.variables` | Probes past their deadline one instance tolerates before it answers results calls as busy. |
<!-- /ilm:parameters -->

The chart also sets `LOGGING_LEVEL_COM_OTILM` from `logging.level` (default `INFO`).

The chart and the operator manifest read the database credentials from a Secret; neither writes them
into the workload.

### Tuning the scanner

The defaults suit most installations. Every value must be positive.

- `DISCOVERY_PROBE_CONNECT_TIMEOUT_MS` drives the duration of a sweep over address space: every
  unreachable address waits out the whole value. The chart sets `300`, which keeps the sweep times
  of earlier releases; the connector's own default of `500` makes a long sweep about 1.7 times
  longer. Clear `discovery.probe.connectTimeoutMs` to use the connector default.
- `DISCOVERY_PROBE_TOTAL_TIMEOUT_MS` and `DISCOVERY_SLICE_SCAN_BUDGET_MS` together must not exceed
  `18000`, so that a results call answers within the 20 seconds ILM Core allows it.
- `DISCOVERY_SLICE_MAX_CONCURRENT` bounds memory: each concurrent slice holds a page of results.
  Beyond it a results call is answered as busy and Core retries it. Lower it, or raise the memory
  and the heap, when the connector runs short of memory; see [Overview](overview.md#sizing).
- `DISCOVERY_SLICE_MAX_PROBES_IN_FLIGHT` bounds open sockets across all slices of an instance. A
  slice that finds none free launches fewer probes rather than failing.
- `DISCOVERY_SLICE_MAX_ABANDONED_PROBES` bounds probe threads blocked past their deadline, such as a
  host-name lookup that cannot be interrupted.

With the chart, set the variables other than the connect timeout through `additionalEnv.variables`;
with the operator, add them to `spec.env`.

### Health probes

The chart probes `/v2/health/readiness` and, at start, `/v2/health/liveness`; its liveness probe
on the same path is off by default (`image.probes.liveness.enabled`). The operator manifest sets
the liveness and readiness probes, and the operator adds a startup probe on the liveness path.

- Liveness and readiness reflect the application only. With the database down the pod stays ready:
  Discovery v2 does not use the database, and every replica shares it, so taking replicas out of
  rotation would stop v2 discovery without helping v1.
- `GET /v2/health` reports the database as a component of its own. With the database down the
  overall status is `DEGRADED` and the answer is still 200; it turns to 503 only when liveness or
  readiness fails. While the database is unreachable the answer takes up to 30 seconds, the
  connection timeout of the database pool, so give a client that checks it a longer timeout. The
  ILM operator's `Healthy` condition reads `/v2/health` with a 10-second timeout: while the
  database is down it turns `False` (`Degraded`) or `Unknown` (`NoAnswer`), and the pod stays
  ready.
- The report carries only the status of each component, never connection details.

Earlier charts probed the actuator paths `/health/liveness` and `/health/readiness`, which the
connector still serves.

### Proxy

The chart's `httpProxy`, `httpsProxy` and `noProxy` values, and the same values under `global`, set
`HTTP_PROXY`, `HTTPS_PROXY` and `NO_PROXY` in the container. The connector's Java runtime does not
read these variables, so with them alone the scans do not go through the proxy: the connector
connects to every target directly. The values are kept so that existing values files stay valid.

To send the scans through an HTTP proxy that accepts `CONNECT`, pass the Java proxy properties in
`JAVA_OPTS` (chart value `javaOpts`), for example
`-Dhttps.proxyHost=proxy.example.com -Dhttps.proxyPort=3128`, and list the hosts to reach directly
in `-Dhttp.nonProxyHosts`. Every probe then opens its connection through the proxy, so the proxy
must reach the targets and allow `CONNECT` to their ports.

### Java runtime

The image does not ship a full Java runtime. It carries one built with `jlink` that contains only the
modules the application resolves, plus `jdk.crypto.ec` for the elliptic-curve handshakes and
certificates the scanner meets.

This constrains `JAVA_OPTS`. An option that needs a module outside that set stops the connector from
starting rather than being ignored, for example a `-javaagent` APM agent whose own dependencies are
missing, remote JMX (`jdk.management.agent`) or an additional security provider. List the modules
that are present with:

```bash
docker run --rm --entrypoint sh hub.omnitrustregistry.com/ilm/ip-discovery-provider:<TAG> -c 'java --list-modules'
```

## Upgrade notes

- The connector migrates its schema with Flyway on start, before it serves requests. The history
  table is `network_schema_history` in the connector's schema. Every migration is additive, so an
  upgrade needs no manual step. Migrations run out of order (`out-of-order`), so a migration added
  in a maintenance release still applies after a later one.
- Replicas that start together take turns: Flyway holds a database lock while it migrates.
- Back up the database before an upgrade; a migration cannot be undone by downgrading the image.
- A pod of a release before 1.8.0 holds each Discovery v2 run in its memory and refuses the
  checkpoints a newer pod hands out, so the two must not serve side by side. The operator manifest
  uses `Recreate`, which removes the old pods before new ones start. The chart tells every old pod
  to stop before a new one starts (`maxSurge: 0`, `maxUnavailable: 100%`); the two overlap only
  while the old pods shut down, out of the Service. Checkpointed runs pause during the gap and
  continue: Core retries their calls until a new pod answers.
- A Discovery v2 run that a 1.7.x pod holds in memory, and a v1 discovery running on an old pod,
  end with that pod. Let running discoveries finish before upgrading from 1.7.x.
- If your `values.yaml` pins `image.tag` or `image.digest`, remove it, or move it to the version
  the chart ships. A provider image before 1.8.0 keeps each Discovery v2 run in the memory of one
  pod, so with several replicas a call that reaches another pod fails its run. Upgrade with your
  saved `values.yaml` (`-f`), not `--reuse-values`, which carries the previous chart's image tag
  forward.
- From chart 1.8.0 the probes use `/v2/health/*`, which images before 1.7.0 do not serve; see
  [Health probes](#health-probes).

## What a chart cannot do

- It does not register the connector in ILM; register it by hand, or use the operator.
- It does not create the database or the database user.
- It does not turn its proxy values into a proxy for the scans; see [Proxy](#proxy).
