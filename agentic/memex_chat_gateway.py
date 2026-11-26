"""Interactive, multi-turn chat agent for Memex MCP using MongoDB AI Gateway."""

import asyncio
import os

from langchain.agents import create_agent
from langchain_mcp_adapters.client import MultiServerMCPClient
from langchain_openai import ChatOpenAI


SYSTEM_PROMPT = """You are an assistant answering questions about data exposed by Memex.
Use the available read-only MCP tools to answer questions. Start by calling
list_entities to discover the available data sources. Then call describe_entity
for the relevant entity to learn its schema and inspect an example record. Treat
that example as observed data, not a complete list of possible values. Use the
actual field names, value formats, and casing shown when creating exact-match
filters. Prefer bounded queries and concise answers.
If the available tools cannot answer the question, explain what is missing.
Use conversation history to understand follow-up questions and keep them about
the same data unless the user changes topic."""


def visible_content(content):
    """Return visible text only; omit opaque/encrypted reasoning blocks."""
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return "\n".join(
            block["text"] for block in content
            if isinstance(block, dict) and block.get("type") == "text" and "text" in block
        )
    return ""


async def chat():
    client = MultiServerMCPClient({
        "memex": {
            "transport": "streamable_http",
            "url": os.environ.get("MEMEX_MCP_URL", "http://localhost:8080/mcp"),
        }
    })
    tools = await client.get_tools()

    model = ChatOpenAI(
        model=os.environ["GROVE_MODEL"],
        base_url="https://ai-gateway.corp.mongodb.com/openai/v1",
        api_key=os.environ["AI_GATEWAY_API_KEY"],
        use_responses_api=True,
    )
    agent = create_agent(model, tools, system_prompt=SYSTEM_PROMPT)
    messages = []

    print("Memex assistant ready. Type 'exit' to quit.")
    while True:
        try:
            question = input("\nYou: ").strip()
        except (EOFError, KeyboardInterrupt):
            print()
            break
        if question.lower() in {"exit", "quit"}:
            break
        if not question:
            continue

        messages.append({"role": "user", "content": question})
        answer = await agent.ainvoke({"messages": messages})
        messages = answer["messages"]
        response = visible_content(messages[-1].content)
        print(f"\nMemex: {response or '(No text response.)'}")


if __name__ == "__main__":
    asyncio.run(chat())
