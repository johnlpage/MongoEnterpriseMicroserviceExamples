import json
import os
import unittest
import urllib.error
import urllib.request

from jsonschema import Draft202012Validator


MEMEX_MCP_URL = os.environ.get("MEMEX_MCP_URL", "http://localhost:8080/mcp")


def mcp_request(method, params=None, request_id=1):
    payload = json.dumps({
        "jsonrpc": "2.0",
        "id": request_id,
        "method": method,
        "params": params or {},
    }).encode()
    request = urllib.request.Request(
        MEMEX_MCP_URL,
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.loads(response.read())


def resolve_local_refs(schema, root=None, seen=None):
    """Assert MCP schemas are self-contained; resolve refs only to explain failures."""
    if seen is None:
        seen = set()
    if isinstance(schema, dict):
        ref = schema.get("$ref")
        if ref:
            if not ref.startswith("#/"):
                raise AssertionError(f"MCP output schema contains non-local ref: {ref}")
            if root is None:
                raise AssertionError(f"MCP output schema has unresolved ref without a root: {ref}")
            node = root
            for token in ref[2:].split("/"):
                token = token.replace("~1", "/").replace("~0", "~")
                if not isinstance(node, dict) or token not in node:
                    raise AssertionError(f"MCP output schema contains dangling ref: {ref}")
                node = node[token]
            if ref in seen:
                return
            seen.add(ref)
            resolve_local_refs(node, root, seen)
        for value in schema.values():
            resolve_local_refs(value, root, seen)
    elif isinstance(schema, list):
        for value in schema:
            resolve_local_refs(value, root, seen)


class McpContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            listed = mcp_request("tools/list")
        except (urllib.error.URLError, TimeoutError) as error:
            raise unittest.SkipTest(f"Memex MCP is not reachable at {MEMEX_MCP_URL}: {error}")
        cls.tools = {tool["name"]: tool for tool in listed["result"]["tools"]}

    def test_query_tool_schema_is_self_contained_and_structured(self):
        tool = self.tools["post_api_inspections_query"]
        output_schema = tool["outputSchema"]
        self.assertEqual("object", output_schema["type"])
        records_schema = output_schema["properties"]["records"]
        self.assertEqual("array", records_schema["type"])
        self.assertNotIn("$ref", json.dumps(output_schema))
        Draft202012Validator.check_schema(output_schema)
        resolve_local_refs(output_schema)

    def test_describe_entity_returns_structured_schema(self):
        self.assertIn("describe_entity", self.tools)
        response = mcp_request(
            "tools/call",
            {"name": "describe_entity", "arguments": {"entity": "VehicleInspection"}},
            request_id=2,
        )
        tool_result = response["result"]
        structured = tool_result["structuredContent"]
        self.assertEqual("VehicleInspection", structured["entity"])
        self.assertIn("testid", structured["schema"]["properties"])
        self.assertIn("fields", structured)
        example = structured["exampleRecord"]
        if example is not None:
            self.assertIn("testid", example)
            self.assertIn("vehicle", example)
            self.assertIn("make", example["vehicle"])
        self.assertIn("exampleRecordNote", structured)
        Draft202012Validator(self.tools["describe_entity"]["outputSchema"]).validate(structured)

    def test_list_entities_returns_sources_before_description(self):
        self.assertIn("list_entities", self.tools)
        response = mcp_request("tools/call", {"name": "list_entities", "arguments": {}}, request_id=4)
        listed = response["result"]["structuredContent"]
        names = {entity["name"] for entity in listed["entities"]}
        self.assertIn("VehicleInspection", names)
        self.assertIn("describe_entity", self.tools)

    def test_query_call_returns_structured_content_matching_declared_output(self):
        response = mcp_request(
            "tools/call",
            {
                "name": "post_api_inspections_query",
                "arguments": {
                    "filter": {},
                    "limit": 1,
                    "projection": {"testid": 1},
                },
            },
            request_id=3,
        )
        result = response["result"]
        self.assertIn("structuredContent", result)
        self.assertIn("content", result)
        structured = result["structuredContent"]
        self.assertIsInstance(structured, dict)
        self.assertIn("records", structured)
        self.assertIsInstance(structured["records"], list)
        Draft202012Validator(self.tools["post_api_inspections_query"]["outputSchema"]).validate(structured)


if __name__ == "__main__":
    unittest.main()
