# Memex Security Plan

## Purpose

Memex now includes an optional, minimal security example that demonstrates REST
and MCP role checks, delegated user identity, and service-layer policy context,
while preserving the existing no-security developer experience.

There is no real authentication system in this example. When enabled, access is
based only on possession of one of two known bearer-token strings, each mapped
directly and exclusively to a role. This is intentionally a demo convention,
not production authentication.

## Optional security mode

Add a configuration flag such as:

```properties
memex.security.enabled=false
```

With security disabled (the default), requests work as they do today and the
existing curl examples require no credentials. With security enabled, requests
to REST API routes and MCP routes must present a recognized bearer token.
Missing, malformed, or unrecognized credentials are rejected; they must never
silently become anonymous or receive a default role.

The flag is implemented through a shared Spring MVC interceptor and
configuration property, so it can be enabled without code changes.

## Demo bearer tokens and roles

When security is enabled, accept exactly these two deliberately simple demo
bearer tokens and map them 1:1 to roles:

| Header | Role | Permissions |
|---|---|---|
| `Authorization: Bearer reader` | `readOnly` | Read operations |
| `Authorization: Bearer writer` | `readWrite` | Read and write operations |

The literal token `reader` always means `readOnly`; `writer` always means
`readWrite`. Reject missing credentials and every other bearer token when
security is enabled. Do not add a user store, credential exchange, token
issuance, JWT validation, or other real authentication mechanism to this demo.
These public, fixed strings are not secrets and are not suitable for a real
deployment. Do not log bearer-token values.

Documentation may note that a real deployment would normally have an
authentication flow that issues a signed JWT and a resource server that
validates it. That is background context only, not part of this plan's
implementation.

## Caller and represented user

Keep the caller's role separate from the optional end-user identity the MCP
agent is acting for:

- **Caller role** — `readOnly` or `readWrite`, established from the bearer token.
- **Acting user** — an optional string such as `john`, supplied by the agent
  with each MCP request to identify the end user it is acting for.

The agent is responsible for including the acting-user value on every MCP
request where it has one. Memex does not infer a value or require it. The MCP
server propagates it unchanged to the REST endpoint it dispatches to, for
example as a separate header:

```http
Authorization: Bearer reader
X-Memex-Acting-User: john
```

Expose these values to business code through a typed request context, for
example:

```text
MemexCallerContext {
  role: readOnly,
  actingUser: john
}
```

At minimum, a service should be able to read and log that it is acting as
`john` when that identity is passed by MCP. If the optional value is absent,
the service receives no acting-user identity. This string is attribution
context only: it does not authenticate the end user, change the bearer token's
role, or prove that the caller is entitled to act for that user. Do not treat
it as an authorization boundary or use it to grant access to user-owned data.

## Request and MCP flow

1. The caller sends one of the known bearer-token strings to Memex.
2. When security is enabled, Memex compares the string with the two demo values
   and resolves its fixed `readOnly` or `readWrite` role. This is token
   recognition for the demo, not a real authentication flow.
3. If the request came through MCP, the agent may include an acting-user string
   on each MCP request. The MCP layer propagates the bearer token and, when
   present, the acting-user identity to the REST endpoint it dispatches to.
   MCP forwards `Authorization` and the optional acting-user header.
4. The REST request independently passes through Memex authentication and
   authorization, including for loopback MCP dispatches.
5. Services receive the caller context for business policy and attribution.

When security is enabled, `/api/**`, `/mcp`, `/mcp/tools`, and `/openapi.json`
require a recognized token. Listing a tool never grants permission to call it.

## Authorization behavior

Enforce these rules when security is enabled:

- `readOnly` can call read operations and cannot call write operations.
- `readWrite` can call both read and write operations.
- A request without a recognized `reader` or `writer` bearer token is denied.
- Authorization applies to REST calls as well as MCP-dispatched calls.

The implemented `MemexAuthorizationInterceptor` enforces roles against explicit
`@MemexAccess(READ|WRITE)` controller annotations. MCP tool calls are also
filtered and denied by role, while dispatched calls still pass through the REST
interceptor. Services receive typed caller context where the controller passes
it, for business-specific behavior and logging.

## MCP discovery and denied tool calls

MCP should make the caller's available tools clear up front, while the service
remains the security authority:

- Advertise read tools to `readOnly` and `readWrite` callers.
- Advertise write tools only to `readWrite` callers, if those operations are
  deliberately exposed to MCP.
- Keep `@McpEndpoint` exposure metadata (such as `READ_ONLY` and
  `NOT_EXPOSED`) distinct from authorization. Exposure controls whether MCP
  publishes a tool; roles control whether an authenticated caller may invoke
  an operation.
- If a `readOnly` caller invokes a write operation directly or through MCP,
  deny it server-side. The MCP response should clearly report insufficient
  permission to the agent rather than returning a successful result or a
  generic internal error.

This gives agents useful affordances without relying on the agent to enforce
security. Filtering the tool list is usability; rejecting unauthorized calls
is enforcement.

The current bulk loader is marked `NOT_EXPOSED`. A `readWrite` role does not
make it available as an MCP tool; exposing it would be a separate deliberate
change to MCP metadata and behavior.

## Service-layer identity and data scope

Services should be able to use the caller role and acting user for business
behavior and audit messages. For example, a service can log that a request is
being processed for `john`, while the authenticated caller role remains
`readOnly`.

The current vehicle-inspection example contains public MOT-style data and has
no owner field, so it does not demonstrate per-user record filtering. If Memex
is used with user-owned entities, add or identify an ownership field (such as
`ownerId`) and enforce user scoping in the service/data-access path for every
relevant operation. User-supplied query filters must not remove or override the
server-enforced scope. This includes ID lookups, raw queries, Atlas Search,
streams, history queries, and aggregations.

For asynchronous or streaming work, capture and pass caller context explicitly
rather than assuming request thread-local state will remain available.

## Example curl usage

With security disabled (default), the current examples continue to work without
credentials:

```shell
curl -s http://localhost:8080/api/inspections/id/123
```

Enable demo security, then use one of the two demo bearer tokens:

```shell
curl -s http://localhost:8080/api/inspections/id/123 \
  -H 'Authorization: Bearer reader'
```

```shell
curl -s -X POST http://localhost:8080/api/inspections \
  -H 'Authorization: Bearer writer' \
  -H 'Content-Type: application/json' \
  -T data.json
```

For each MCP request, the agent can send its caller token and, when available,
an optional acting-user identity such as `john`; MCP propagates the identity to
the REST operation it invokes. The agent is responsible for including this
value on every request where it is known. `reader` may invoke read tools, while
`writer` may invoke read and write operations that are exposed to MCP.

## Audit and verification

Record useful attribution for allowed and denied operations: role, acting user
when present, route or tool, and outcome. Never log bearer-token values.

Verification should cover:

- Security disabled preserves unauthenticated existing behavior.
- With security enabled, missing, malformed, and unrecognized bearer tokens
  are rejected.
- `reader` can read but cannot write, through both REST and MCP.
- `writer` can read and write operations allowed by endpoint exposure and
  policy.
- MCP forwards the bearer token and, when supplied, the acting-user identity to
  its REST dispatch on every request.
- A denied MCP write returns a clear permission error to the agent.
- MCP tool discovery reflects the caller's role but does not replace
  server-side authorization.
- Services can access the optional acting-user context for logging and business
  behavior; absence of the value is handled explicitly.
- If user-owned data is introduced, callers cannot alter data scope through
  arguments or filters.
- Streaming and history operations preserve caller context where relevant.

## Implementation direction

The implementation uses a conditional web interceptor and a small demo
bearer-token check mapping `reader` to `readOnly` and `writer` to `readWrite`.
It uses a typed caller-context abstraction for the role and acting user. The
demo token check and MCP context propagation are isolated from business logic.
A production authentication system would be a separate future design and is
out of scope here.

## Code review walkthrough

Review the implementation in this order to follow a request from the
configuration switch through authorization and service context:

1. **Start with the setting and token mapping**
   - `src/main/resources/application.properties` sets
     `memex.security.enabled=false` by default.
   - `src/main/java/com/johnlpage/memex/security/MemexSecurity.java` reads that
     flag and maps exactly `Bearer reader` to `READ_ONLY` and `Bearer writer`
     to `READ_WRITE`. This is a fixed string comparison, not a credential
     exchange, JWT parser, or identity provider.

2. **Follow REST authorization**
   - `src/main/java/com/johnlpage/memex/config/MemexSecurityWebConfig.java`
     registers the MVC interceptor.
   - `src/main/java/com/johnlpage/memex/security/MemexAuthorizationInterceptor.java`
     requires a recognized bearer token for protected routes when enabled,
     creates request context, and checks each `/api/**` route's
     `@MemexAccess` classification.
   - `MemexAccess.java` and `MemexOperation.java` define the explicit `READ`
     and `WRITE` operation markers. Check the controller annotations alongside
     the mappings: `VehicleInspectionController.java` marks reads as `READ`
     and the bulk loader as `WRITE`.

3. **Trace the MCP path**
   - `src/main/java/com/johnlpage/memex/mcp/McpController.java` receives
     `Authorization` and the optional `X-Memex-Acting-User` header. It filters
     `tools/list` and returns a specific JSON-RPC permission error when a
     caller tries a known but unavailable tool.
   - `McpExposure.java` describes MCP publication (`READ_ONLY`, `READ_WRITE`,
     or `NOT_EXPOSED`); it is distinct from REST authorization.
   - `McpDiscoveryService.java` combines MCP exposure with `@MemexAccess` for
     role-aware discovery, then forwards the bearer token and optional acting
     user to the local REST route. The REST interceptor checks the dispatched
     request again. Review both checks: tool-list filtering is a usability
     feature, while server-side authorization is the enforcement point.

4. **Inspect where services receive the user identity**
   - `security/MemexCallerContext.java` contains the resolved role and optional
     acting-user string.
   - `MemexSecurity.contextFor()` builds that context from the current request.
   - The inspection controller passes it into query, history, and downstream
     services. The service implementations log the acting user when present;
     absence is allowed. This value is attribution context, not proof of user
     identity or a permission grant.

5. **Check generated code stays aligned**
   - `templates/controller/Controller.java.template` adds access annotations
     and passes caller context to generated operations.
   - `templates/service/QueryService.java.template`,
     `templates/service/HistoryService.java.template`, and
     `templates/service/DownstreamService.java.template` carry the optional
     context into generated service-layer examples.
   - `templates/scripts/generate-entity.groovy` selects those templates when
     scaffolding a new entity.

6. **Use tests as executable review examples**
   - `src/test/java/com/johnlpage/memex/security/MemexSecurityTest.java` covers
     the exact token-to-role mapping, disabled mode, optional user identity,
     and REST read/write decisions.
   - `src/test/java/com/johnlpage/memex/mcp/McpControllerTest.java` covers
     invalid MCP credentials and the permission-denied response.
   - `src/test/java/com/johnlpage/memex/mcp/McpDiscoveryServiceTest.java` covers
     role-filtered tool discovery, required route classification, and
     propagation of bearer and acting-user headers to REST dispatch.

For a concise behavioral summary and curl examples, also review the security
section in `README.md` and the MCP notes in `MCP_TOOLS.md`.
