package com.johnlpage.memex.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import jakarta.servlet.http.HttpServletRequest;
import com.johnlpage.memex.security.MemexSecurity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Minimal stateless MCP HTTP endpoint and runtime-generated OpenAPI document. */
@RestController
public class McpController {
  private static final String PROTOCOL_VERSION = "2025-03-26";

  private final McpDiscoveryService discovery;
  private final ObjectMapper objectMapper;
  private final MemexSecurity security;

  @Autowired
  public McpController(McpDiscoveryService discovery, ObjectMapper objectMapper, MemexSecurity security) {
    this.discovery = discovery;
    this.objectMapper = objectMapper;
    this.security = security;
  }

  public McpController(McpDiscoveryService discovery, ObjectMapper objectMapper) {
    this(discovery, objectMapper, new MemexSecurity(false));
  }

  @PostMapping(value = "/mcp", consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<ObjectNode> handle(@RequestBody JsonNode request, HttpServletRequest httpRequest) {
    if (security.isEnabled() && !security.isProtectedCredential(httpRequest.getHeader("Authorization"))) {
      ObjectNode failure = error(request.get("id"), -32001, "Bearer token must be reader or writer");
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(failure);
    }
    JsonNode id = request.get("id");
    String method = request.path("method").asText();
    JsonNode params = request.path("params");
    try {
      ObjectNode result = switch (method) {
        case "initialize" -> initialize();
        case "notifications/initialized", "notifications/cancelled" -> null;
        case "ping" -> objectMapper.createObjectNode();
        case "tools/list" -> listTools(httpRequest);
        case "tools/call" -> callTool(params, httpRequest);
        default -> throw new McpProtocolException(-32601, "Method not found: " + method);
      };
      if (id == null || result == null) return ResponseEntity.accepted().build();
      ObjectNode response = jsonRpcEnvelope(id);
      response.set("result", result);
      return ResponseEntity.ok(response);
    } catch (McpProtocolException e) {
      return ResponseEntity.ok(error(id, e.code, e.getMessage()));
    } catch (UnknownToolException e) {
      return ResponseEntity.ok(error(id, -32602, e.getMessage()));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.ok(error(id, -32602, e.getMessage()));
    } catch (Exception e) {
      return ResponseEntity.ok(error(id, -32603, "Tool execution failed: " + e.getMessage()));
    }
  }

  @GetMapping("/mcp")
  public ResponseEntity<Void> getMcpStream() {
    return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
        .header(HttpHeaders.ALLOW, "POST")
        .build();
  }

  @GetMapping(value = "/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
  public ObjectNode openApi() {
    if (!discovery.isInitialized()) return objectMapper.createObjectNode();
    return discovery.openApiDocument();
  }

  @GetMapping(value = "/mcp/tools", produces = MediaType.APPLICATION_JSON_VALUE)
  public ArrayNode toolsCatalog(HttpServletRequest request) {
    ArrayNode tools = objectMapper.createArrayNode();
    if (!discovery.isInitialized()) return tools;
    if (security.isEnabled()) {
      discovery.tools(request == null ? null : request.getHeader("Authorization"), security).forEach(tools::add);
    } else {
      discovery.tools().forEach(tools::add);
    }
    return tools;
  }

  public ArrayNode toolsCatalog() {
    return toolsCatalog(null);
  }

  private ObjectNode initialize() {
    ObjectNode result = objectMapper.createObjectNode();
    result.put("protocolVersion", PROTOCOL_VERSION);
    ObjectNode capabilities = result.putObject("capabilities");
    capabilities.putObject("tools").put("listChanged", false);
    ObjectNode serverInfo = result.putObject("serverInfo");
    serverInfo.put("name", "memex");
    serverInfo.put("version", "1.0");
    return result;
  }

  private ObjectNode listTools(HttpServletRequest request) {
    ObjectNode result = objectMapper.createObjectNode();
    ArrayNode tools = result.putArray("tools");
    if (!discovery.isInitialized()) return result;
    if (security.isEnabled()) {
      discovery.tools(request == null ? null : request.getHeader("Authorization"), security).forEach(tools::add);
    } else {
      discovery.tools().forEach(tools::add);
    }
    return result;
  }

  private ObjectNode callTool(JsonNode params, HttpServletRequest request) throws Exception {
    String name = params.path("name").asText();
    if (name.isBlank()) throw new IllegalArgumentException("Tool name is required");
    String authorization = request == null ? null : request.getHeader("Authorization");
    String actingUser = request == null ? null : request.getHeader(MemexSecurity.ACTING_USER_HEADER);
    if (discovery.isKnownTool(name) && !discovery.isAvailableTool(name, authorization, security)) {
      throw new McpProtocolException(-32003, "Insufficient permission for MCP tool: " + name);
    }
    if (!discovery.isAvailableTool(name, authorization, security)) {
      throw new UnknownToolException("Unknown or unavailable MCP tool: " + name);
    }
    JsonNode arguments = params.path("arguments");
    JsonNode value = discovery.callTool(name, arguments, authorization, actingUser, security);
    ObjectNode result = objectMapper.createObjectNode();
    ArrayNode content = result.putArray("content");
    ObjectNode text = content.addObject();
    text.put("type", "text");
    text.put("text", objectMapper.writeValueAsString(value));
    result.set("structuredContent", structuredContent(name, value));
    result.put("isError", false);
    return result;
  }

  private JsonNode structuredContent(String toolName, JsonNode value) {
    if (value == null || value.isNull()) return objectMapper.createObjectNode();
    if ((toolName.endsWith("_query") || toolName.endsWith("_search")) && value.isArray()) {
      ObjectNode wrapped = objectMapper.createObjectNode();
      wrapped.set("records", value.deepCopy());
      return wrapped;
    }
    return value.deepCopy();
  }

  private ObjectNode error(JsonNode id, int code, String message) {
    if (id == null) return objectMapper.createObjectNode();
    ObjectNode response = jsonRpcEnvelope(id);
    ObjectNode error = response.putObject("error");
    error.put("code", code);
    error.put("message", message == null ? "Request failed" : message);
    return response;
  }

  private ObjectNode jsonRpcEnvelope(JsonNode id) {
    ObjectNode response = objectMapper.createObjectNode();
    response.put("jsonrpc", "2.0");
    response.set("id", id.deepCopy());
    return response;
  }

  private static final class McpProtocolException extends RuntimeException {
    private final int code;

    private McpProtocolException(int code, String message) {
      super(message);
      this.code = code;
    }
  }

  private static final class UnknownToolException extends RuntimeException {
    private UnknownToolException(String message) { super(message); }
  }
}
