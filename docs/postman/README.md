# Postman collection

`network-discovery-provider.postman_collection.json` is a manual test collection for this
connector's own HTTP interface. Use it to exercise a locally running connector by hand, with no
ILM Core involved. Import it together with `network-discovery-provider.postman_environment.json`
and select the **Network Discovery Provider - Local** environment, so the requests resolve
`{{connectorUrl}}` and the scripts save their variables there.

## Starting the connector locally

The connector keeps its v1 discoveries and its schema history in PostgreSQL, so it needs a
database. With Docker, from the repository root:

```bash
docker network create ndp-local
docker run -d --name ndp-postgres --network ndp-local \
  -e POSTGRES_DB=ndp -e POSTGRES_USER=ndp -e POSTGRES_PASSWORD=ndp \
  postgres:18-alpine

docker build -t network-discovery-provider:local .
docker run --rm --name ndp --network ndp-local -p 8080:8080 \
  -e JDBC_URL=jdbc:postgresql://ndp-postgres:5432/ndp \
  -e JDBC_USERNAME=ndp -e JDBC_PASSWORD=ndp \
  network-discovery-provider:local
```

Or run it without a container against a PostgreSQL on `localhost:5432`:

```bash
JDBC_URL=jdbc:postgresql://localhost:5432/ndp JDBC_USERNAME=ndp JDBC_PASSWORD=ndp \
mvn spring-boot:run
```

The connector creates its schema (`network`, or `DB_SCHEMA`) on startup.

## Variables

The environment holds no secrets.

| Variable | Purpose |
|---|---|
| `connectorUrl` | Base URL of the running connector (default `http://localhost:8080`). |
| `scanHost` | Host the discovery requests scan (default `www.example.com`). Any IP address or hostname the connector can reach. |
| `scanPort` | Port the discovery requests scan (default `443`). |
| `runId` | Run id of the v2 walkthrough. Set by the initiate request on every run. |
| `checkpoint` | Checkpoint of the v2 walkthrough, as ILM Core would keep it. Set by the initiate and results requests. |
| `v1DiscoveryUuid` | UUID of the v1 discovery. Set by the discover request. |

## Folders

1. **Connector baseline**: info, health and metrics.
2. **Legacy v1 endpoints**: supported functions and health.
3. **Attributes v2**: the attribute registry and its callback.
4. **Discovery v2: metadata**: the resources a run discovers and the run attributes.
5. **Discovery v2: run walkthrough**: initiate, status, stop, resume, one results slice, status
   and cancel, the way ILM Core drives a run. Run it in order; it can be run again at any time.
6. **Discovery v1 (deprecated)**: attribute validation, then a v1 discovery that is started,
   polled every 2 seconds until it completes, and deleted. Deleting a v1 discovery does not stop
   its scan, so the walkthrough stops instead of deleting when the discovery fails or is still
   running after two minutes.

The discovery folders open real TLS connections to `scanHost` and `scanPort`. Point them only at
hosts you are allowed to scan.

## Running with newman

```bash
npx newman run docs/postman/network-discovery-provider.postman_collection.json \
  -e docs/postman/network-discovery-provider.postman_environment.json \
  --env-var connectorUrl=http://localhost:8080
```

Add `--env-var scanHost=10.0.0.5 --env-var scanPort=8443` to scan another target.
