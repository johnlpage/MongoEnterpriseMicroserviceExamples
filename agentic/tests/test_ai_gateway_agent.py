import asyncio
import contextlib
import io
import os
import sys
from pathlib import Path
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parents[1]))


@unittest.skipUnless(
    os.environ.get("RUN_AI_GATEWAY_TEST") == "1",
    "Set RUN_AI_GATEWAY_TEST=1 to run the credentialed AI Gateway integration test.",
)
class AiGatewayAgentTest(unittest.TestCase):
    def test_langgraph_agent_uses_mcp_schema_then_queries(self):
        self.assertTrue(os.environ.get("AI_GATEWAY_API_KEY"), "AI_GATEWAY_API_KEY is required")
        self.assertTrue(os.environ.get("GROVE_MODEL"), "GROVE_MODEL is required")
        import memex_agent_gateway

        # Exercise the exact executable module shown in the tutorial.
        trace = io.StringIO()
        with contextlib.redirect_stdout(trace):
            answer = asyncio.run(memex_agent_gateway.run_agent(trace=True))
        trace_output = trace.getvalue()
        self.assertIn("[agent -> tool] describe_entity", trace_output)
        self.assertIn("[agent -> tool] list_entities", trace_output)
        self.assertIn("[agent -> tool] post_api_inspections_query", trace_output)
        self.assertIn('"exampleRecord"', trace_output)
        self.assertTrue('"make"' in trace_output and '"FORD"' in trace_output)
        self.assertNotIn("encrypted_content", trace_output)
        self.assertNotIn("gAAAA", trace_output)
        messages = answer["messages"]
        tool_calls = [call for message in messages for call in getattr(message, "tool_calls", [])]
        called_names = [call.get("name") for call in tool_calls]
        self.assertIn("describe_entity", called_names, f"Agent tool calls: {called_names}")
        self.assertIn("post_api_inspections_query", called_names, f"Agent tool calls: {called_names}")
        describe_message = next(
            message for message in messages
            if getattr(message, "type", "") == "tool" and getattr(message, "name", "") == "describe_entity"
        )
        self.assertIsNotNone(describe_message)
        tool_errors = [
            message.content for message in messages
            if getattr(message, "type", "") == "tool" and getattr(message, "status", "") == "error"
        ]
        self.assertEqual([], tool_errors, f"Agent had MCP tool errors: {tool_errors}")
        final_text = memex_agent_gateway.final_text(answer)
        self.assertTrue(final_text, "Agent returned an empty final response")
        print(final_text)

    def test_visible_content_does_not_render_encrypted_reasoning_blocks(self):
        import memex_agent_gateway

        content = [
            {"type": "reasoning", "encrypted_content": "do-not-print"},
            {"type": "text", "text": "Visible answer"},
        ]
        self.assertEqual("Visible answer", memex_agent_gateway.visible_content(content))


if __name__ == "__main__":
    unittest.main()
