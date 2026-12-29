import http from "node:http";
import { timingSafeEqual } from "node:crypto";
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/streamableHttp.js";
import { z } from "zod";

// Label diagnostics are collected by the read workflow after this deployment is live.
const PORT = Number(process.env.PORT || 3000);
const BRIDGE_VERSION = "1.2.0";
const MCP_ACCESS_TOKEN = process.env.MCP_ACCESS_TOKEN || "";
const GRAFANA_URL = (process.env.GRAFANA_URL || "").replace(/\/+$/, "");
const GRAFANA_TOKEN = process.env.GRAFANA_SERVICE_ACCOUNT_TOKEN || "";
const configuredLokiUid = process.env.GRAFANA_LOKI_UID || "";
// Grafana Cloud datasource UID is grafanacloud-logs; normalize the obsolete guessed UID.
const LOKI_UID = configuredLokiUid === "grafanacloud-dappertractor2680-logs" ? "grafanacloud-logs" : configuredLokiUid;
const TEMPO_UID = process.env.GRAFANA_TEMPO_UID || "";

function configured() {
  return Boolean(MCP_ACCESS_TOKEN && GRAFANA_URL && GRAFANA_TOKEN && LOKI_UID && TEMPO_UID);
}
function authorized(req) {
  const header = req.headers.authorization || "";
  const supplied = Buffer.from(header.startsWith("Bearer ") ? header.slice(7) : "");
  const expected = Buffer.from(MCP_ACCESS_TOKEN);
  return expected.length > 0 && supplied.length === expected.length && timingSafeEqual(supplied, expected);
}
function safeBaseUrl() {
  const url = new URL(GRAFANA_URL);
  if (url.protocol !== "https:" && url.hostname !== "localhost" && url.hostname !== "127.0.0.1") {
    throw new Error("Grafana URL must use HTTPS");
  }
  return url;
}
async function grafanaGet(path, params = {}) {
  if (!configured()) throw new Error("Grafana bridge is not configured");
  const url = new URL(GRAFANA_URL);
  url.pathname = `${url.pathname.replace(/\/$/, "")}/api/datasources/proxy/uid/${encodeURIComponent(path.uid)}/${path.endpoint}`;
  for (const [key, value] of Object.entries(params)) url.searchParams.set(key, String(value));
  const response = await fetch(url, {
    headers: { Authorization: `Bearer ${GRAFANA_TOKEN}`, Accept: "application/json" },
    signal: AbortSignal.timeout(20000)
  });
  const text = await response.text();
  if (!response.ok) throw new Error(`Grafana query failed with HTTP ${response.status}: ${text.slice(0, 500)}`);
  if (text.length > 1_500_000) throw new Error("Grafana response exceeded the 1.5 MB safety limit");
  return JSON.parse(text);
}
async function grafanaApiGet(endpoint) {
  if (!configured()) throw new Error("Grafana bridge is not configured");
  const url = new URL(GRAFANA_URL);
  url.pathname = `${url.pathname.replace(/\/$/, "")}/${endpoint.replace(/^\//, "")}`;
  const response = await fetch(url, {
    headers: { Authorization: `Bearer ${GRAFANA_TOKEN}`, Accept: "application/json" },
    signal: AbortSignal.timeout(20000)
  });
  const text = await response.text();
  if (!response.ok) throw new Error(`Grafana API check failed with HTTP ${response.status}: ${text.slice(0, 500)}`);
  return JSON.parse(text);
}
function makeServer() {
  const server = new McpServer({ name: "skytaps-grafana-readonly", version: BRIDGE_VERSION });

  server.tool(
    "check_grafana_permissions",
    "Read the current Grafana service-account permissions to diagnose access to SkyTaps data sources. This tool is read-only.",
    {},
    async () => {
      const data = await grafanaApiGet("api/access-control/user/permissions");
      return { content: [{ type: "text", text: JSON.stringify(data).slice(0, 200000) }] };
    }
  );

  server.tool(
    "inspect_loki_labels",
    "Inspect available Loki label names and common label values over a bounded recent time window. Read-only diagnostic.",
    { since_minutes: z.number().int().min(1).max(1440).default(1440) },
    async ({ since_minutes }) => {
      const end = Math.floor(Date.now() / 1000);
      const start = end - since_minutes * 60;
      const labels = await grafanaGet(
        { uid: LOKI_UID, endpoint: "loki/api/v1/labels" },
        { start, end }
      );
      const names = Array.isArray(labels.data) ? labels.data : [];
      const candidates = ["service_name", "service", "app", "job", "filename", "instance", "namespace", "cluster", "container"];
      const values = {};
      for (const name of candidates.filter((item) => names.includes(item))) {
        try {
          const result = await grafanaGet(
            { uid: LOKI_UID, endpoint: `loki/api/v1/label/${encodeURIComponent(name)}/values` },
            { start, end }
          );
          values[name] = Array.isArray(result.data) ? result.data.slice(0, 100) : result;
        } catch (error) {
          values[name] = { error: error instanceof Error ? error.message : "unknown error" };
        }
      }
      return { content: [{ type: "text", text: JSON.stringify({ window_minutes: since_minutes, labels: names, common_label_values: values }).slice(0, 200000) }] };
    }
  );

  server.tool(
    "search_skytaps_logs",
    "Read SkyTaps diagnostic log events from Grafana Loki. Defaults to the SkyTaps service selector. This tool is read-only.",
    {
      query: z.string().min(1).max(1000).default('{service_name="skytaps"}'),
      since_minutes: z.number().int().min(1).max(1440).default(60),
      // Optional exact Loki nanosecond bounds allow the workflow to split dense periods.
      start: z.string().regex(/^\d{1,24}$/).optional(),
      end: z.string().regex(/^\d{1,24}$/).optional(),
      limit: z.number().int().min(1).max(1000).default(1000)
    },
    async ({ query, since_minutes, start: requestedStart, end: requestedEnd, limit }) => {
      let start;
      let end;
      if (requestedStart !== undefined || requestedEnd !== undefined) {
        if (requestedStart === undefined || requestedEnd === undefined)
          throw new Error("Both start and end nanosecond bounds are required");
        const startNs = BigInt(requestedStart);
        const endNs = BigInt(requestedEnd);
        const maxWindowNs = BigInt(1440 * 60) * 1_000_000_000n;
        if (startNs <= 0n || endNs <= startNs || endNs - startNs > maxWindowNs)
          throw new Error("Invalid Loki time bounds: expected a positive window up to 24 hours");
        start = requestedStart;
        end = requestedEnd;
      } else {
        const endSeconds = Math.floor(Date.now() / 1000);
        end = endSeconds;
        start = endSeconds - since_minutes * 60;
      }
      const data = await grafanaGet(
        { uid: LOKI_UID, endpoint: "loki/api/v1/query_range" },
        { query, start, end, limit, direction: "backward" }
      );
      const response = {
        ...data,
        _bridge_query: { start: String(start), end: String(end), limit }
      };
      return { content: [{ type: "text", text: JSON.stringify(response).slice(0, 1_400_000) }] };
    }
  );

  server.tool(
    "search_skytaps_traces",
    "Search SkyTaps diagnostic traces in Grafana Tempo. Uses a bounded recent time window. This tool is read-only.",
    {
      since_minutes: z.number().int().min(1).max(1440).default(60),
      limit: z.number().int().min(1).max(200).default(50),
      tags: z.string().max(1000).default('{resource.service.name="skytaps"}')
    },
    async ({ since_minutes, limit, tags }) => {
      const end = Math.floor(Date.now() / 1000);
      const start = end - since_minutes * 60;
      const data = await grafanaGet(
        { uid: TEMPO_UID, endpoint: "api/search" },
        { start, end, limit, q: tags }
      );
      return { content: [{ type: "text", text: JSON.stringify(data).slice(0, 1_400_000) }] };
    }
  );

  server.tool(
    "get_skytaps_trace",
    "Fetch one SkyTaps trace by trace ID from Grafana Tempo. This tool is read-only.",
    { trace_id: z.string().regex(/^[a-fA-F0-9]{32}$/) },
    async ({ trace_id }) => {
      const data = await grafanaGet(
        { uid: TEMPO_UID, endpoint: `api/traces/${encodeURIComponent(trace_id)}` }
      );
      return { content: [{ type: "text", text: JSON.stringify(data).slice(0, 1_400_000) }] };
    }
  );

  return server;
}

const httpServer = http.createServer(async (req, res) => {
  if (req.url === "/healthz" && req.method === "GET") {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ ok: true, service: "skytaps-grafana-readonly-mcp", version: BRIDGE_VERSION, revision: process.env.RENDER_GIT_COMMIT || "unknown", configured: configured(), features: { loki_time_bounds: true, loki_max_page_size: 1000 } }));
    return;
  }
  if (req.url !== "/mcp") {
    res.writeHead(404).end();
    return;
  }
  if (!authorized(req)) {
    res.writeHead(401, { "www-authenticate": "Bearer" }).end();
    return;
  }
  if (req.method !== "POST") {
    res.writeHead(405, { Allow: "POST" }).end();
    return;
  }

  let raw = "";
  try {
    for await (const chunk of req) {
      raw += chunk;
      if (raw.length > 1_000_000) throw new Error("Request body too large");
    }
    const parsedBody = raw ? JSON.parse(raw) : undefined;
    const transport = new StreamableHTTPServerTransport({ sessionIdGenerator: undefined });
    const mcp = makeServer();
    await mcp.connect(transport);
    await transport.handleRequest(req, res, parsedBody);
    res.on("close", () => { void transport.close(); void mcp.close(); });
  } catch (error) {
    if (!res.headersSent) {
      res.writeHead(400, { "content-type": "application/json" });
      res.end(JSON.stringify({ error: error instanceof Error ? error.message : "Bad request" }));
    }
  }
});

httpServer.listen(PORT, "0.0.0.0", () => {
  console.log(`SkyTaps Grafana read-only MCP bridge listening on ${PORT}`);
});
