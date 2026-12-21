# Deploying network-discovery-provider with the ILM operator

This directory holds a `Connector` custom-resource manifest
(`network-discovery-provider.connector.yaml`) for deploying this connector
into a Kubernetes cluster where the ILM operator manages its lifecycle, as an
alternative to the Helm chart at
[`deploy/charts/network-discovery-provider`](../charts/network-discovery-provider)
(see [Relation to the Helm chart](#relation-to-the-helm-chart) below for
which to use when).

From one `Connector` object the operator renders a Deployment, a Service,
and a dedicated ServiceAccount, then keeps them converged. When the
manifest's `registration` block is present, the operator also registers the
connector with ILM Core once it reports `Running`, using the connector's
own in-cluster Service URL
(`http://<name>.<namespace>.svc.cluster.local:<port>`); Core discovers the
Discovery Provider v2 interface by calling `GET /v2/info`.

The operator registers the v2 generation of the connector only. The same
connector also serves the deprecated v1 Discovery Provider (kind
`IP-Hostname`); register it by hand only if something still needs it, as
described in
[4. Register the v1 Discovery Provider](#4-register-the-v1-discovery-provider).

## 1. Prepare the prerequisites

The image `hub.omnitrustregistry.com/ilm/ip-discovery-provider` is public,
so the cluster needs no pull secret. It keeps its historical name; the
connector itself is `network-discovery-provider`.

The connector stores the runs of the v1 Discovery Provider and the
certificates they found in PostgreSQL. Create a database and a user that may
create a schema in it; on its first start the connector creates the schema
named by `DB_SCHEMA` (`network` by default) and migrates it.

Create the Secret the manifest's `secretRefs` names, in the target
namespace, with the keys the Helm chart's own Secret uses:

```bash
kubectl -n <NAMESPACE> create secret generic network-discovery-provider-secret \
  --from-literal=username=<DB_USERNAME> \
  --from-literal=password=<DB_PASSWORD>
```

The connector scans the hosts and ports a discovery names, so its pods need
outbound TCP to them. The NetworkPolicy the operator renders restricts
inbound traffic only; do not add a policy that restricts egress unless it
admits every target you intend to scan.

## 2. Install the ILM operator and its CRDs

The `Connector` CRD and its controller live in the ILM operator's own
repository; install them there first if the target cluster does not
already have them. Confirm the CRD is present:

```bash
kubectl get crd connectors.otilm.com
```

## 3. Apply the Connector CR

Edit `network-discovery-provider.connector.yaml`, replacing every
`<PLACEHOLDER>` (see [Placeholders](#placeholders) below), then:

```bash
kubectl apply -f network-discovery-provider.connector.yaml
kubectl -n <NAMESPACE> get connector network-discovery-provider
kubectl -n <NAMESPACE> get deploy,pods,svc -l app.kubernetes.io/name=network-discovery-provider
```

Watch it become `Running` and, if `registration` is set, registered:

```bash
kubectl -n <NAMESPACE> describe connector network-discovery-provider
```

The operator registers the connector after the pod runs, so registration can
fail on its own. Once registered, `status.registration.uuid` holds the
connector's UUID in the platform. A failed registration shows the condition
reason `RegistrationFailed` with the platform's answer, and an event of the
same name.

For start-up failures, read the pod log:

```bash
kubectl -n <NAMESPACE> logs deploy/network-discovery-provider -f
```

The connector migrates its schema before it serves requests and stops when
it cannot reach the database, so a pod that restarts during start-up usually
cannot reach PostgreSQL with the given `JDBC_URL` and credentials; the log
says which.

## 4. Register the v1 Discovery Provider

The v1 Discovery Provider is deprecated and will be removed; new discoveries
should use the v2 registration. If you still need v1, register the same
Service URL a second time, without a version, so that Core discovers it
through `GET /v1`. Through the ILM UI, add a connector with the URL
`http://network-discovery-provider.<NAMESPACE>.svc.cluster.local:8080` and
authentication type `None`; or through the API:

```bash
curl -X POST -H "Content-Type: application/json" \
  --data '{"name": "Network-Discovery-Provider-v1", "url": "http://network-discovery-provider.<NAMESPACE>.svc.cluster.local:8080", "authType": "none"}' \
  <ILM_CORE_API_URL>/v1/connector/register
```

Then follow
[`docs/site/integration-guide.md`](../../docs/site/integration-guide.md) to
create a discovery.

## Relation to the Helm chart

Both deployment paths set the same environment variables; they differ only
in who reconciles the resulting Deployment:

- Use the Helm chart at
  [`deploy/charts/network-discovery-provider`](../charts/network-discovery-provider)
  for a normal Kubernetes deployment managed with `helm install`/`helm
  upgrade`. The chart builds `JDBC_URL` from its `database` values and
  creates `network-discovery-provider-secret` from them unless
  `existingSecret` names another Secret.
- Use this `Connector` manifest when the ILM operator manages the
  connector's lifecycle instead, for example alongside other connectors and
  platform components the operator already owns in the same cluster.

## Placeholders

| Placeholder | Meaning |
|---|---|
| `<NAMESPACE>` | Target Kubernetes namespace for the Connector, e.g. `ilm`. |
| `<IMAGE_TAG>` | The image tag to deploy, e.g. a released version such as `1.8.0`. |
| `<JDBC_URL>` | JDBC URL of the PostgreSQL database, e.g. `jdbc:postgresql://postgres.ilm.svc:5432/ilmdb?characterEncoding=UTF-8`. |
| `<DB_USERNAME>`, `<DB_PASSWORD>` | Database credentials stored in `network-discovery-provider-secret`. |
| `<ILM_CORE_API_URL>` | ILM Core's base API URL, `/api` prefix included, e.g. `http://core.<PLATFORM_NAMESPACE>.svc.cluster.local:8080/api`. Required only when the manifest's `registration` block is kept. |

## Notes

- `spec.service.port` must equal the `PORT` value in `spec.env`; the
  connector's registered URL is built from `service.port`.
- Health probe paths are `/v2/health/liveness` and `/v2/health/readiness`;
  metrics are served at `/v1/metrics`.
- The tuning variables of the scanner (`DISCOVERY_PROBE_*`,
  `DISCOVERY_SLICE_*`) can be added to `spec.env`; see
  [`docs/site/configuration.md`](../../docs/site/configuration.md#configuration-reference).
- Registration runs once. The operator does not deregister on CR delete;
  remove the Core-side connector registrations by hand if the CR is deleted.
- Deleting the CR leaves the database and the Secret in place.
