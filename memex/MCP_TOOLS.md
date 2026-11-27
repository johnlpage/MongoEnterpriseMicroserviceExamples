# Memex MCP tools

This document describes the tools exposed by a Memex build created with
`mvn clean package -Pwith-mcp`. Tool discovery is generated from Spring MVC
routes and `@McpEndpoint` metadata at application startup. The authoritative
live catalog is `GET /mcp/tools`, or MCP `tools/list` at `POST /mcp`.

## Discovery tools

### `list_entities`

Lists entities that have at least one endpoint explicitly classified
`READ_ONLY`. Each entry includes:

- `name` — model/entity name used with `describe_entity`
- `apiPath` — REST base path, such as `/api/inspections`
- `readOperations` — discovered MCP tool names for that entity
- `exampleAvailable` — whether an entity `/query` tool can provide a bounded sample

Use this first when the agent does not know which data sources the service
exposes.

### `describe_entity`

Input: `{ "entity": "VehicleInspection" }`

Returns the generated JSON Schema, top-level declared fields, and one randomly
selected example from a bounded sample of at most five records obtained through
the entity's existing read-only `/query` endpoint when available. It includes a
note that examples show observed values and formats, not the complete allowed
value set. If there are no records, `exampleRecord` is `null` with an explanation.

This is useful for discovering exact stored casing and formats before composing
filters. Entities that do not have a read-only `/query` endpoint can still be
described, but will not have a sampled record.

## Entity operation tools

For each API endpoint annotated `@McpEndpoint(exposure = READ_ONLY)`, MCP creates
a tool named from the HTTP verb and route. Examples from the default service:

| MCP tool | REST route | Purpose |
|---|---|---|
| `get_api_inspections_id_id` | `GET /api/inspections/id/{id}` | Fetch an inspection by ID |
| `get_api_inspections_model_model` | `GET /api/inspections/model/{model}` | Find by vehicle model with paging |
| `post_api_inspections_byexample` | `POST /api/inspections/byExample` | Query by non-null example fields |
| `post_api_inspections_query` | `POST /api/inspections/query` | Filter/project/sort inspection records |
| `post_api_inspections_search` | `POST /api/inspections/search` | Atlas Search for inspection records |
| `get_api_inspections_asof` | `GET /api/inspections/asOf` | Read a historical inspection version |
| `get_api_vehicles_id_id` | `GET /api/vehicles/id/{id}` | Fetch a vehicle and its inspections |

The exact catalog depends on which controllers are present in the running
application. Routes marked `NOT_EXPOSED`, including the bulk loader, are omitted.
Read-only POST routes are included because exposure is explicitly classified,
not inferred from the HTTP verb. Optional demo role checks are disabled by
default. With `memex.security.enabled=true`, send `Authorization: Bearer reader`
or `Authorization: Bearer writer`; the catalog is filtered to the caller's
role. An optional `X-Memex-Acting-User` header on MCP requests is forwarded to
the REST operation for service-level attribution.

## Where tools are implemented

| Source file | Responsibility |
|---|---|
| `src/main/java/com/johnlpage/memex/mcp/McpEndpoint.java` | Developer-authored endpoint description, exposure, and optional request/response schema metadata |
| `src/main/java/com/johnlpage/memex/mcp/McpExposure.java` | MCP availability classifications (`READ_ONLY`, `READ_WRITE`, `NOT_EXPOSED`) |
| `src/main/java/com/johnlpage/memex/security/MemexAccess.java` | Explicit `READ`/`WRITE` authorization metadata enforced on REST routes |
| `src/main/java/com/johnlpage/memex/mcp/McpDiscoveryService.java` | Discovers Spring routes, generates schemas/tool names, builds entity discovery and examples, validates MCP arguments, and dispatches calls through Spring HTTP routes |
| `src/main/java/com/johnlpage/memex/mcp/McpController.java` | MCP JSON-RPC endpoint (`/mcp`), role-filtered tool catalog (`/mcp/tools`), and OpenAPI endpoint (`/openapi.json`) |
| `src/main/java/com/johnlpage/memex/VehicleInspection/controller/VehicleInspectionController.java` | Default vehicle-inspection routes and their MCP classifications/descriptions |
| `src/main/java/com/johnlpage/memex/security/MemexAuthorizationInterceptor.java` | Optional bearer-token role validation and `@MemexAccess` enforcement on REST operations |
| `templates/controller/Controller.java.template` | MCP metadata added to generated entity controllers |
| `src/test/java/com/johnlpage/memex/mcp/McpDiscoveryServiceTest.java` | Route discovery, exposure and schema-discovery tests |
| `src/test/java/com/johnlpage/memex/mcp/McpControllerTest.java` | MCP protocol and structured tool-response tests |

To publish an endpoint as an MCP tool, annotate its controller method with
`@McpEndpoint`. Routes without that annotation are ignored by MCP discovery.
`@MemexAccess` is optional metadata for role authorization, not an MCP discovery
requirement. With demo security enabled, an operation missing `@MemexAccess`
is denied to both roles; it does not default to read access. Dynamic JSON
request bodies should define `requestSchema` so the tool arguments are
understandable to MCP clients.

When demo security is enabled, include `X-Memex-Acting-User` on each MCP HTTP
request where the agent knows the represented end user. Memex forwards the
optional value with the bearer token to each dispatched REST operation.
