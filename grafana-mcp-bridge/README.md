# SkyTaps Grafana read-only MCP bridge

This small service exposes Grafana Loki and Tempo queries as read-only MCP tools. It does not receive or reuse the Android OTLP write token.

## Required environment variables

- `MCP_ACCESS_TOKEN`: long random secret used by the MCP client to authenticate to this bridge.
- `GRAFANA_URL`: base URL of the Grafana Cloud stack, for example `https://your-stack.grafana.net`.
- `GRAFANA_SERVICE_ACCOUNT_TOKEN`: a separate Grafana service-account token with Viewer/read-only permissions and permission to query the two data sources.
- `GRAFANA_LOKI_UID`: UID of the Loki data source in Grafana.
- `GRAFANA_TEMPO_UID`: UID of the Tempo data source in Grafana.

The Grafana token must not be an Admin token. Grant only the permissions needed to query the selected Loki and Tempo data sources. Never place credentials in source control, Android resources, issue comments, or chat messages.

## Deploy

Deploy this directory as a Node web service (Node 22 or newer). Set the environment variables in the hosting provider's secret/environment settings. The service listens on `PORT`, exposes `GET /healthz`, and the MCP endpoint is `POST /mcp`.

The MCP endpoint requires `Authorization: Bearer <MCP_ACCESS_TOKEN>`. Configure the ChatGPT custom MCP connector with this endpoint and the same bearer token, if custom MCP connectors are enabled for the ChatGPT account.

## Available tools

- `search_skytaps_logs`: query Loki over a bounded recent time window (up to 24 hours).
- `search_skytaps_traces`: search Tempo over a bounded recent time window.
- `get_skytaps_trace`: fetch one trace by ID.

All tools are read-only. The service limits query windows, result counts, request sizes, response sizes, and timeouts. It does not expose Grafana dashboard editing, alert changes, data deletion, or arbitrary Grafana API calls.

## Important

The bridge is not connected to a Grafana account until it is deployed and configured with the correct stack URL, data-source UIDs, and a separate read-only service-account token. A successful Android OTLP write test alone does not prove that Loki/Tempo data sources are queryable.
