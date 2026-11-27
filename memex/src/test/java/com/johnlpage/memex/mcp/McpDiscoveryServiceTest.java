package com.johnlpage.memex.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.johnlpage.memex.VehicleInspection.model.VehicleInspection;
import java.lang.reflect.Method;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.client.RestClient;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.http.MediaType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.http.HttpMethod.POST;
import com.johnlpage.memex.security.MemexAccess;
import com.johnlpage.memex.security.MemexOperation;

class McpDiscoveryServiceTest {
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final RequestMappingHandlerMapping mapping = mock(RequestMappingHandlerMapping.class);

  @Test
  void discoversReadOnlyGetAndPostRoutesAndOmitsWrites() throws Exception {
    TestEndpoints controller = new TestEndpoints();
    Map<RequestMappingInfo, HandlerMethod> routes = Map.of(
        route("/api/things/{id}", RequestMethod.GET), handler(controller, "getById", String.class),
        route("/api/things/query", RequestMethod.POST), handler(controller, "query", Map.class),
        route("/api/things", RequestMethod.POST), handler(controller, "load", String.class),
        route("/api/things/write", RequestMethod.POST), handler(controller, "write", String.class));
    when(mapping.getHandlerMethods()).thenReturn(routes);
    McpDiscoveryService discovery = service();

    discovery.discoverEndpoints();

    assertEquals(5, discovery.tools().size());
    assertTrue(discovery.isReadOnlyTool("get_api_things_id"));
    assertTrue(discovery.isReadOnlyTool("post_api_things_query"));
    assertTrue(discovery.isReadOnlyTool("describe_entity"));
    assertTrue(discovery.isReadOnlyTool("list_entities"));
    assertFalse(discovery.isReadOnlyTool("post_api_things"));
    assertTrue(discovery.isAvailableTool("post_api_things_write", "Bearer writer", new com.johnlpage.memex.security.MemexSecurity(true)));
    assertFalse(discovery.isAvailableTool("post_api_things_write", "Bearer reader", new com.johnlpage.memex.security.MemexSecurity(true)));
    assertFalse(discovery.tools("Bearer reader", new com.johnlpage.memex.security.MemexSecurity(true)).stream()
        .anyMatch(tool -> tool.path("name").asText().equals("post_api_things_write")));
    assertTrue(discovery.tools("Bearer writer", new com.johnlpage.memex.security.MemexSecurity(true)).stream()
        .anyMatch(tool -> tool.path("name").asText().equals("post_api_things_write")));
    assertTrue(discovery.openApiDocument().toString().contains("NOT_EXPOSED"));
    var queryTool = discovery.tools().stream()
        .filter(tool -> tool.path("name").asText().equals("post_api_things_query"))
        .findFirst().orElseThrow();
    assertEquals("object", queryTool.path("outputSchema").path("type").asText());
    assertEquals("array", queryTool.path("outputSchema").path("properties").path("records").path("type").asText());
    assertFalse(queryTool.path("outputSchema").toString().contains("$ref"));
    assertTrue(discovery.openApiDocument().toString().contains("x-memex-access"));
    assertEquals("integer", discovery.describeEntity("VehicleInspection", null).path("schema").path("properties")
        .path("testid").path("type").asText());
    var describeTool = discovery.tools().stream()
        .filter(tool -> tool.path("name").asText().equals("describe_entity"))
        .findFirst().orElseThrow();
    assertTrue(describeTool.path("outputSchema").path("properties").has("exampleRecord"));
    var listedEntities = discovery.listEntities();
    assertEquals(1, listedEntities.path("count").asInt());
    assertEquals("VehicleInspection", listedEntities.path("entities").get(0).path("name").asText());
    var listTool = discovery.tools().stream()
        .filter(tool -> tool.path("name").asText().equals("list_entities"))
        .findFirst().orElseThrow();
    assertTrue(listTool.path("outputSchema").path("properties").has("entities"));
  }

  @Test
  void schemaDescriptionIncludesRandomExampleSelectedFromBoundedReadQuery() throws Exception {
    McpDiscoveryService discovery = service();
    var records = objectMapper.createArrayNode();
    records.addObject().put("vehicle", "FORD");
    records.addObject().put("vehicle", "AUDI");
    records.addObject().put("vehicle", "HONDA");

    for (int attempt = 0; attempt < 30; attempt++) {
      var selected = discovery.chooseRandomExample(records);
      assertTrue(records.toString().contains(selected.toString()));
    }
    assertTrue(discovery.chooseRandomExample(objectMapper.createArrayNode()).isNull());
  }

  @Test
  void queryOutputSchemaAllowsNullForProjectedModelFields() throws Exception {
    TestEndpoints controller = new TestEndpoints();
    Method method = TestEndpoints.class.getMethod("queryVehicleInspections", Map.class);
    when(mapping.getHandlerMethods()).thenReturn(Map.of(
        route("/api/things/{id}", RequestMethod.GET), handler(controller, "getById", String.class),
        route("/api/things/projected-query", RequestMethod.POST), new HandlerMethod(controller, method)));

    McpDiscoveryService discovery = service();
    discovery.discoverEndpoints();

    var queryTool = discovery.tools().stream()
        .filter(tool -> tool.path("name").asText().equals("post_api_things_projected_query"))
        .findFirst().orElseThrow();
    var testMileageTypes = queryTool.path("outputSchema").path("properties").path("records")
        .path("items").path("properties").path("testmileage").path("type");
    assertTrue(testMileageTypes.isArray());
    assertTrue(testMileageTypes.toString().contains("integer"));
    assertTrue(testMileageTypes.toString().contains("null"));

    var collectionSchema = queryTool.path("outputSchema").path("properties").path("records")
        .path("items").path("properties").path("vehicle").path("properties")
        .path("inspections");
    assertTrue(collectionSchema.path("type").toString().contains("array"));
    assertTrue(collectionSchema.path("type").toString().contains("null"));
    assertTrue(collectionSchema.path("items").path("type").toString().contains("object"));
  }

  @Test
  void ignoresApiEndpointWithoutMcpEndpoint() throws Exception {
    TestEndpoints controller = new TestEndpoints();
    Method method = TestEndpoints.class.getMethod("unclassified");
    when(mapping.getHandlerMethods()).thenReturn(Map.of(
        route("/api/things/unclassified", RequestMethod.GET), new HandlerMethod(controller, method)));

    McpDiscoveryService discovery = service();
    discovery.discoverEndpoints();
    assertTrue(discovery.tools().isEmpty());
  }

  @Test
  void mcpEndpointWithoutAccessTagIsIgnoredAndUnavailableToEveryRole() throws Exception {
    TestEndpoints controller = new TestEndpoints();
    Method method = TestEndpoints.class.getMethod("missingAccess");
    when(mapping.getHandlerMethods()).thenReturn(Map.of(
        route("/api/things/missing-access", RequestMethod.GET), new HandlerMethod(controller, method)));

    McpDiscoveryService discovery = service();
    discovery.discoverEndpoints();

    var demoSecurity = new com.johnlpage.memex.security.MemexSecurity(true);
    assertTrue(discovery.isKnownTool("get_api_things_missing_access"));
    assertFalse(discovery.isAvailableTool("get_api_things_missing_access", "Bearer reader", demoSecurity));
    assertFalse(discovery.isAvailableTool("get_api_things_missing_access", "Bearer writer", demoSecurity));
    assertFalse(discovery.tools("Bearer reader", demoSecurity).stream()
        .anyMatch(tool -> tool.path("name").asText().equals("get_api_things_missing_access")));
    assertFalse(discovery.tools("Bearer writer", demoSecurity).stream()
        .anyMatch(tool -> tool.path("name").asText().equals("get_api_things_missing_access")));
    assertFalse(discovery.openApiDocument().path("paths").path("/api/things/missing-access")
        .path("get").has("x-memex-access"));
  }

  @Test
  void mcpDispatchForwardsBearerTokenAndOptionalActingUser() throws Exception {
    TestEndpoints controller = new TestEndpoints();
    when(mapping.getHandlerMethods()).thenReturn(Map.of(
        route("/api/things/query", RequestMethod.POST), handler(controller, "query", Map.class)));
    RestClient.Builder clientBuilder = RestClient.builder();
    MockRestServiceServer server = MockRestServiceServer.bindTo(clientBuilder).build();
    MockEnvironment environment = new MockEnvironment().withProperty("server.port", "8080");
    McpDiscoveryService discovery = new McpDiscoveryService(mapping, objectMapper, environment, clientBuilder);
    discovery.discoverEndpoints();
    server.expect(requestTo("http://127.0.0.1:8080/api/things/query"))
        .andExpect(method(POST))
        .andExpect(header("Authorization", "Bearer reader"))
        .andExpect(header("X-Memex-Acting-User", "john"))
        .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

    discovery.callTool("post_api_things_query", objectMapper.readTree("{\"filter\":{}}"),
        "Bearer reader", "john", new com.johnlpage.memex.security.MemexSecurity(false));

    server.verify();
  }

  private McpDiscoveryService service() {
    return new McpDiscoveryService(mapping, objectMapper, new MockEnvironment(), RestClient.builder());
  }

  private RequestMappingInfo route(String path, RequestMethod method) {
    return RequestMappingInfo.paths(path).methods(method).build();
  }

  private HandlerMethod handler(Object bean, String method, Class<?> parameterType) throws Exception {
    return new HandlerMethod(bean, bean.getClass().getMethod(method, parameterType));
  }

  static class TestEndpoints {
    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Get a record by ID.")
    @MemexAccess(MemexOperation.READ)
    @GetMapping("/things/{id}")
    public org.springframework.http.ResponseEntity<VehicleInspection> getById(@PathVariable("id") String id) {
      return org.springframework.http.ResponseEntity.ok(new VehicleInspection());
    }

    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Query records.",
        requestSchema = "{\"type\":\"object\",\"properties\":{\"filter\":{\"type\":\"object\"}}}",
        responseSchema = "{\"type\":\"array\",\"items\":{\"type\":\"object\"}}")
    @MemexAccess(MemexOperation.READ)
    @PostMapping("/things/query")
    public String query(@RequestBody Map<String, Object> request) { return "{}"; }

    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Query inspection records.",
        requestSchema = "{\"type\":\"object\",\"properties\":{\"filter\":{\"type\":\"object\"}}}",
        responseSchema = "{\"type\":\"array\",\"items\":{\"$ref\":\"#/components/schemas/VehicleInspection\"}}")
    @MemexAccess(MemexOperation.READ)
    @PostMapping("/things/projected-query")
    public String queryVehicleInspections(@RequestBody Map<String, Object> request) { return "[]"; }

    @McpEndpoint(exposure = McpExposure.NOT_EXPOSED, description = "Bulk load records.")
    @MemexAccess(MemexOperation.WRITE)
    @PostMapping("/things")
    public String load(@RequestBody String request) { return "loaded"; }

    @McpEndpoint(exposure = McpExposure.READ_WRITE, description = "Write a record.",
        requestSchema = "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}}}")
    @MemexAccess(MemexOperation.WRITE)
    @PostMapping("/things/write")
    public String write(@RequestBody String request) { return "written"; }

    @GetMapping("/things/unclassified")
    public String unclassified() { return "not described"; }

    @McpEndpoint(exposure = McpExposure.READ_ONLY, description = "Missing access tag.")
    @GetMapping("/things/missing-access")
    public String missingAccess() { return "missing"; }
  }
}
