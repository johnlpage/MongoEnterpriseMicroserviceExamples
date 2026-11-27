# Memex: first run and MCP agent

This tutorial takes you from generated test records to a working Memex API, then
connects an agent to Memex through MCP. Run the commands from the repository
root unless a step says otherwise. You need Java 17+, Maven, `curl`, `jq`, and a
MongoDB instance reachable by Memex.

## Chapter 1 — Generate, load, and test the API

### 1. Generate sample inspection data

Build DataGen and create 10,000 example records:

```shell
cd DataGen
mvn clean package
java -jar target/DataGen-1.0.jar Inspections 10000 ../mot.json
cd ..
```

This writes `mot.json` in the repository root as newline-delimited JSON.

### 2. Configure and run Memex

Memex's default MongoDB URI is `mongodb://localhost:27055`. If your MongoDB
instance uses a different address, edit `memex/src/main/resources/application.properties`
and set `spring.data.mongodb.uri` to the connection URI you use. Alternatively,
set `SPRING_DATA_MONGODB_URI` in your environment before starting Memex.

Build and start Memex:

```shell
cd memex
mvn clean package
export SPRING_DATA_MONGODB_URI=mongodb://localhost:55162
java -jar target/memex-1.0.jar
```

This default build does **not** include MCP. If you plan to continue to Chapter
2, build with MCP enabled instead:

```shell
mvn clean package -Pwith-mcp
java -jar target/memex-1.0.jar
```

Leave this terminal running. Wait for the startup preflight checks to finish.
Open another terminal at the repository root for the following commands.

### 3. Load the generated records

```shell
curl -s -X POST "http://localhost:8080/api/inspections?updateStrategy=REPLACE" \
  -H "Content-Type: application/json" \
  -T mot.json | jq
```

The response reports inserts, updates, and deletes. On the first load, you
should see records inserted.

### 4. Read a record with curl

First ask the query endpoint for one inspection ID:

```shell
INSPECTION_ID=$(curl -s -X POST "http://localhost:8080/api/inspections/query" \
  -H "Content-Type: application/json" \
  -d '{"filter":{},"limit":1,"projection":{"testid":1}}' \
  | jq -r '.[0].testid')
echo "$INSPECTION_ID"
```

Then fetch that record by ID:

```shell
curl -s "http://localhost:8080/api/inspections/id/$INSPECTION_ID" | jq
```

You have now generated data, loaded it into MongoDB, and read it through the
ordinary REST API.

## Chapter 2 — Discover and use Memex through MCP

MCP lets an agent harness discover Memex's read tools and call them by name.
Memex is already running from Chapter 1; it serves MCP at
`http://localhost:8080/mcp`.

This chapter requires Memex to be running from the MCP-enabled build. If you
started the default build in Chapter 1, stop it, then from the `memex` directory
run `mvn clean package -Pwith-mcp` and restart `target/memex-1.0.jar`. The
`clean` ensures classes from one build mode do not remain in the other build's
output.

### 1. List the tools Memex exposes

You can inspect the simple tool catalog:

```shell
curl -s http://localhost:8080/mcp/tools | jq
```

Or use the MCP `tools/list` request:

```shell
curl -s http://localhost:8080/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}' | jq
```

Look for `list_entities`, `describe_entity`, and `post_api_inspections_query`. Memex discovers
routes at startup. The query is a POST route, but it is read-only and available
to agents. The bulk loader is not listed.

### 2. Discover available data entities

Before asking for a schema, list the data sources that have read-only MCP
operations:

```shell
curl -s http://localhost:8080/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_entities","arguments":{}}}' | jq
```

Each entry includes its entity name, API path, read tools, and whether a bounded
example query is available.

### 3. Ask MCP for an entity schema and example

Use the schema-discovery tool before composing a query. This request describes
the default inspection model and returns its field names and JSON Schema:

```shell
curl -s http://localhost:8080/mcp \
  -H 'Content-Type: application/json' \
  -d '{
    "jsonrpc":"2.0",
    "id":2,
    "method":"tools/call",
    "params":{
      "name":"describe_entity",
      "arguments":{"entity":"VehicleInspection"}
    }
  }' | jq
```

Use the model/JSON field names returned by this tool to form filters and
projections. A flexible `payload` map can contain additional fields that are
not part of the declared model schema.

The response includes the schema, field names, and one randomly selected
example from at most five records. Use the example to see actual value formats
and casing; it is a sample, not the complete allowed-value list.

### 4. Call a Memex tool with curl

This asks for up to three Ford inspections:

```shell
curl -s http://localhost:8080/mcp \
  -H 'Content-Type: application/json' \
  -d '{
    "jsonrpc":"2.0",
    "id":2,
    "method":"tools/call",
    "params":{
      "name":"post_api_inspections_query",
      "arguments":{
        "filter":{"vehicle.make":"FORD"},
        "limit":3,
        "projection":{"testid":1,"vehicle.make":1}
      }
    }
  }' | jq
```

MCP returns the tool result in `result.content[0].text`. The query supports
`filter`, `projection`, `sort`, `skip`, and `limit`; MCP limits `limit` to 1000.
No Memex credential is needed with the default configuration
(`memex.security.enabled=false`). For the optional demo role checks, enable the
flag and send `Authorization: Bearer reader` or `Authorization: Bearer writer`.

### 5. Let a LangGraph agent discover, inspect, and call the tool

Install LangChain, the LangGraph MCP adapter, and the OpenAI model integration. This agent uses
OpenAI, so it needs an OpenAI API key for the language model. That key is not
used to connect to Memex; Memex's MCP security is disabled by default.

```shell
python -m pip install langchain langchain-mcp-adapters langchain-openai
export OPENAI_API_KEY="your-key"
```

Save this as `memex_agent.py`:

```python
import asyncio

from langchain.agents import create_agent
from langchain_mcp_adapters.client import MultiServerMCPClient
from langchain_openai import ChatOpenAI


async def main():
    client = MultiServerMCPClient({
        "memex": {
            "transport": "streamable_http",
            "url": "http://localhost:8080/mcp",
        }
    })

    tools = await client.get_tools()
    agent = create_agent(ChatOpenAI(model="gpt-4o-mini"), tools)
    answer = await agent.ainvoke({
        "messages": "First inspect the VehicleInspection schema with describe_entity, "
                    "then find up to three Ford inspections and give me their IDs."
    })
    final = answer["messages"][-1].content
    if isinstance(final, list):
        final = "\n".join(
            block["text"] for block in final
            if isinstance(block, dict) and block.get("type") == "text" and "text" in block
        )
    print(final)


asyncio.run(main())
```

Run the agent:

```shell
python memex_agent.py
```

LangGraph asks the model which discovered Memex tool to call, then sends the
tool request over MCP. The tool names and schemas come from the running Memex
service; after adding an annotated endpoint and restarting Memex, reconnect or
refresh the MCP tools to discover it.

### 6. Inspect the generated API description

The OpenAPI document describes the Spring endpoints, request/response
structures, and MCP exposure classification:

```shell
curl -s http://localhost:8080/openapi.json | jq
```

MCP security is disabled by default in this example. When enabled, the demo
bearer roles control access to REST operations and filter MCP tool discovery.
The tool catalog also excludes endpoints marked `NOT_EXPOSED`; this exposure
classification is separate from role authorization.

## Appendix A — Use MongoDB's internal AI Gateway

If you have access to MongoDB's internal AI Gateway, you can use it as the
LangGraph model provider instead of the public OpenAI API. Memex's MCP URL and
the agent request stay the same; only the model connection changes.

Install the same Python packages:

```shell
python -m pip install langchain langchain-mcp-adapters langchain-openai
```

Set your AI Gateway API key and a Grove model ID enabled for that key:

```shell
export AI_GATEWAY_API_KEY="your-ai-gateway-key"
export GROVE_MODEL="your-enabled-model-id"
```

The runnable example is [`memex_agent_gateway.py`](memex_agent_gateway.py). It
connects to MCP, asks the agent to call `describe_entity` first, then queries
the data using the discovered schema and a random example selected from a
bounded sample of at most five records. The example's values are observations,
not a complete set of allowed values. It reads `GROVE_MODEL` and
`AI_GATEWAY_API_KEY` from the environment. While it runs, it prints each
agent-selected MCP tool, its arguments, and a short preview of the tool result.
This makes multiple calls visible, for example when the agent tries a generic
query and then Atlas Search. The trace shows observable tool activity, not the
model's private reasoning. For `describe_entity`, the trace separately prints
the random example record when one is available, even if the schema/field-list
preview was truncated.

For `query` and `search` MCP calls, Memex returns structured content as
`{"records": [...]}` so LangChain can validate it as an object. The underlying
Spring REST endpoint response is unchanged; this wrapper is only on the MCP
tool response.

Responses API output can contain encrypted reasoning blocks. The example only
renders text blocks from tool results and the final answer; it deliberately
does not print encrypted payloads.

Run the agent:

```shell
python agentic/memex_agent_gateway.py
```

The AI Gateway key authenticates model requests to the gateway. It is not sent
to Memex; Memex's MCP security remains disabled by default in this example.

### Interactive multi-turn chat

For open-ended questions and follow-ups, run
[`memex_chat_gateway.py`](memex_chat_gateway.py):

```shell
python agentic/memex_chat_gateway.py
```

It asks what you want to know, retains the conversation history for follow-up
questions, and tells the agent generically to discover the relevant entity
schema and example before querying. Type `exit` to stop. It prints user-facing
text only, not encrypted Responses API reasoning payloads.

## Appendix B — Run the agent integration checks

The checks in `agentic/tests` verify the live MCP tool schemas, call
`describe_entity` and confirm `structuredContent` is returned, and optionally
run the LangGraph example through the internal AI Gateway.

Create a local virtual environment and install the test/client dependencies:

```shell
python3 -m venv agentic/.venv
agentic/.venv/bin/python -m pip install langchain langchain-mcp-adapters langchain-openai jsonschema
```

Start Memex using the MCP-enabled build, then from the repository root run the
local protocol/schema checks:

```shell
agentic/.venv/bin/python -m unittest discover -s agentic/tests -v
```

To also run the gateway-backed LangGraph check, load the gateway credentials
from your approved environment and set the opt-in flag. The test reads
`AI_GATEWAY_API_KEY` and `GROVE_MODEL` from the process environment and never
prints them:

```shell
set -a
source /tmp/env
set +a
RUN_AI_GATEWAY_TEST=1 agentic/.venv/bin/python -m unittest agentic.tests.test_ai_gateway_agent -v
```
