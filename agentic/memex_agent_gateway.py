"""LangGraph agent example using Memex MCP and MongoDB's internal AI Gateway."""

import asyncio
import json
import os

from langchain_mcp_adapters.client import MultiServerMCPClient
from langchain.agents import create_agent
from langchain_openai import ChatOpenAI


def visible_content(content):
    """Render visible text only; never print opaque/encrypted reasoning blocks."""
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return "\n".join(
            block["text"] for block in content
            if isinstance(block, dict) and block.get("type") == "text" and "text" in block
        )
    return ""


def trace_tool_result(message, max_chars=3000):
    rendered = visible_content(message.content)
    if not rendered:
        return "(no text result)"
    if len(rendered) > max_chars:
        return rendered[:max_chars] + f"… [truncated; {len(rendered)} chars total]"
    return rendered


async def run_agent(trace=True):
    client = MultiServerMCPClient({
        "memex": {
            "transport": "streamable_http",
            "url": os.environ.get("MEMEX_MCP_URL", "http://localhost:8080/mcp"),
        }
    })

    tools = await client.get_tools()

    llm = ChatOpenAI(
        model=os.environ["GROVE_MODEL"],  # A model ID enabled for your key
        base_url="https://ai-gateway.corp.mongodb.com/openai/v1",
        api_key=os.environ["AI_GATEWAY_API_KEY"],
        use_responses_api=True,
    )

    agent = create_agent(llm, tools)
    inputs = {
        "messages": "First call list_entities to discover the available entity names. "
                    "Then call describe_entity for VehicleInspection. Inspect the "
                    "exampleRecord and use the exact representation and casing it shows "
                    "when filtering. Then use only post_api_inspections_query to find up "
                    "to three Ford inspections and give me their IDs."
    }
    messages = []
    async for event in agent.astream(inputs, stream_mode="updates"):
        for node_name, update in event.items():
            new_messages = update.get("messages", []) if isinstance(update, dict) else []
            if not isinstance(new_messages, list):
                new_messages = [new_messages]
            for message in new_messages:
                messages.append(message)
                if not trace:
                    continue
                if getattr(message, "tool_calls", None):
                    for call in message.tool_calls:
                        print(f"\n[agent -> tool] {call.get('name')}", flush=True)
                        print(json.dumps(call.get("args", {}), indent=2, default=str), flush=True)
                elif getattr(message, "type", "") == "tool":
                    print(f"\n[tool -> agent] {message.name}", flush=True)
                    result_preview = trace_tool_result(message)
                    if message.name == "describe_entity":
                        try:
                            payload = json.loads(visible_content(message.content))
                            example = payload.get("exampleRecord")
                            if example is None:
                                result_preview += "\nObserved example: none (no records in the sample)."
                            else:
                                result_preview += "\nObserved example record:\n" + json.dumps(
                                    example, indent=2, default=str
                                )
                        except (json.JSONDecodeError, AttributeError, TypeError):
                            pass
                    print(result_preview, flush=True)
    return {"messages": messages}


def final_text(answer):
    messages = answer.get("messages", [])
    if not messages:
        return ""
    content = messages[-1].content
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return "\n".join(
            block["text"] for block in content
            if isinstance(block, dict) and block.get("type") == "text" and "text" in block
        )
    return str(content)


async def main():
    answer = await run_agent()
    print("\n[final answer]")
    print(final_text(answer))


if __name__ == "__main__":
    asyncio.run(main())
