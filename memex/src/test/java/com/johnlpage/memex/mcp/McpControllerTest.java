package com.johnlpage.memex.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.any;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class McpControllerTest {
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final McpDiscoveryService discovery = mock(McpDiscoveryService.class);
  private final McpController controller = new McpController(discovery, objectMapper);

  @Test
  void initializeReturnsMcpProtocolAndToolCapability() {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("jsonrpc", "2.0");
    request.put("id", 1);
    request.put("method", "initialize");

    ObjectNode response = controller.handle(request, null).getBody();

    assertEquals("2.0", response.path("jsonrpc").asText());
    assertEquals("2025-03-26", response.path("result").path("protocolVersion").asText());
    assertTrue(response.path("result").path("capabilities").has("tools"));
  }

  @Test
  void toolsListUsesAutomaticallyDiscoveredToolDefinitions() {
    ObjectNode definition = objectMapper.createObjectNode();
    definition.put("name", "get_api_records_id_id");
    definition.put("description", "Get record by ID.");
    definition.set("inputSchema", objectMapper.createObjectNode().put("type", "object"));
    when(discovery.tools()).thenReturn(List.of(definition));
    when(discovery.isInitialized()).thenReturn(true);
    ObjectNode request = objectMapper.createObjectNode();
    request.put("jsonrpc", "2.0");
    request.put("id", 2);
    request.put("method", "tools/list");

    ObjectNode response = controller.handle(request, null).getBody();

    assertEquals("get_api_records_id_id", response.path("result").path("tools").get(0).path("name").asText());
  }

  @Test
  void notificationsDoNotReturnJsonRpcResponse() {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("jsonrpc", "2.0");
    request.put("method", "notifications/initialized");

    ResponseEntity<ObjectNode> response = controller.handle(request, null);
    assertEquals(202, response.getStatusCode().value());
  }

  @Test
  void unknownToolReturnsInvalidParamsError() throws Exception {
    when(discovery.isReadOnlyTool("missing")).thenReturn(false);
    ObjectNode request = objectMapper.createObjectNode();
    request.put("jsonrpc", "2.0");
    request.put("id", 3);
    request.put("method", "tools/call");
    ObjectNode params = request.putObject("params");
    params.put("name", "missing");
    params.set("arguments", objectMapper.createObjectNode());

    ObjectNode response = controller.handle(request, null).getBody();

    assertEquals(-32602, response.path("error").path("code").asInt());
  }

  @Test
  void toolCallReturnsStructuredContentForSchemaBearingTools() throws Exception {
    when(discovery.isReadOnlyTool("post_api_inspections_query")).thenReturn(true);
    ObjectNode toolResult = objectMapper.createObjectNode();
    toolResult.putArray("records").addObject().put("testid", 7);
    when(discovery.isKnownTool("post_api_inspections_query")).thenReturn(true);
    when(discovery.isAvailableTool(eq("post_api_inspections_query"), isNull(), any())).thenReturn(true);
    when(discovery.callTool(eq("post_api_inspections_query"), any(), isNull(), isNull(), any()))
        .thenReturn(toolResult);
    ObjectNode request = objectMapper.createObjectNode();
    request.put("jsonrpc", "2.0");
    request.put("id", 4);
    request.put("method", "tools/call");
    ObjectNode params = request.putObject("params");
    params.put("name", "post_api_inspections_query");
    params.set("arguments", objectMapper.createObjectNode());

    ObjectNode response = controller.handle(request, null).getBody();

    JsonNode structured = response.path("result").path("structuredContent");
    assertEquals(7, structured.path("records").get(0).path("testid").asInt());
    assertTrue(response.path("result").path("content").isArray());
  }

  @Test
  void deniedWriterToolReturnsPermissionError() throws Exception {
    when(discovery.isKnownTool("post_api_things_write")).thenReturn(true);
    when(discovery.isAvailableTool(eq("post_api_things_write"), eq("Bearer reader"), any())).thenReturn(false);
    ObjectNode request = objectMapper.createObjectNode();
    request.put("jsonrpc", "2.0");
    request.put("id", 5);
    request.put("method", "tools/call");
    ObjectNode params = request.putObject("params");
    params.put("name", "post_api_things_write");
    params.set("arguments", objectMapper.createObjectNode());
    MockHttpServletRequest httpRequest = new MockHttpServletRequest();
    httpRequest.addHeader("Authorization", "Bearer reader");

    ObjectNode response = controller.handle(request, httpRequest).getBody();

    assertEquals(-32003, response.path("error").path("code").asInt());
    assertTrue(response.path("error").path("message").asText().contains("Insufficient permission"));
  }

  @Test
  void invalidCredentialIsRejectedWhenSecurityEnabled() {
    McpController secured = new McpController(discovery, objectMapper, new com.johnlpage.memex.security.MemexSecurity(true));
    ObjectNode request = objectMapper.createObjectNode();
    request.put("jsonrpc", "2.0");
    request.put("id", 6);
    request.put("method", "tools/list");
    MockHttpServletRequest httpRequest = new MockHttpServletRequest();

    ResponseEntity<ObjectNode> response = secured.handle(request, httpRequest);

    assertEquals(401, response.getStatusCode().value());
  }
}
