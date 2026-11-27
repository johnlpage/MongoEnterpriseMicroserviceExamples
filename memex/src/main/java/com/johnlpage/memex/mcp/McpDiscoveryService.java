package com.johnlpage.memex.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.event.EventListener;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ValueConstants;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import com.johnlpage.memex.security.MemexAccess;
import com.johnlpage.memex.security.MemexOperation;
import com.johnlpage.memex.security.MemexRole;
import com.johnlpage.memex.security.MemexSecurity;

/** Discovers explicitly classified Spring MVC routes and publishes them as MCP tools. */
@Service
public class McpDiscoveryService {
  private static final int MAX_STREAM_BYTES = 262_144;

  private final RequestMappingHandlerMapping handlerMapping;
  private final ObjectMapper objectMapper;
  private final Environment environment;
  private final RestClient restClient;
  private final Map<String, DiscoveredEndpoint> endpoints = new ConcurrentHashMap<>();
  private volatile boolean initialized;

  public McpDiscoveryService(
      @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping handlerMapping,
      ObjectMapper objectMapper,
      Environment environment,
      RestClient.Builder restClientBuilder) {
    this.handlerMapping = handlerMapping;
    this.objectMapper = objectMapper;
    this.environment = environment;
    this.restClient = restClientBuilder.build();
  }

  @EventListener(ApplicationReadyEvent.class)
  public void discoverEndpoints() {
    Map<String, DiscoveredEndpoint> discovered = new LinkedHashMap<>();
    handlerMapping.getHandlerMethods().forEach((mapping, handler) -> register(mapping, handler, discovered));
    endpoints.clear();
    endpoints.putAll(discovered);
    initialized = true;
  }

  public boolean isInitialized() {
    return initialized;
  }

  private void register(
      RequestMappingInfo mapping, HandlerMethod handler, Map<String, DiscoveredEndpoint> discovered) {
    Set<String> patterns = mapping.getPatternValues();
    boolean apiRoute = patterns.stream().anyMatch(path -> path.startsWith("/api/"));
    boolean mcpRoute = patterns.stream().anyMatch(path -> path.equals("/mcp")
        || path.equals("/mcp/tools") || path.equals("/openapi.json"));
    if (mcpRoute) {
      return;
    }

    Method method = handler.getMethod();
    McpEndpoint metadata = AnnotatedElementUtils.findMergedAnnotation(method, McpEndpoint.class);
    if (!apiRoute && metadata == null) return;
    if (metadata == null) {
      throw new IllegalStateException(
          "API endpoint must declare @McpEndpoint: " + method.getDeclaringClass().getName() + "." + method.getName());
    }
    if (AnnotatedElementUtils.findMergedAnnotation(method, MemexAccess.class) == null) {
      throw new IllegalStateException("API endpoint must declare @MemexAccess: " + method);
    }
    MemexAccess access = AnnotatedElementUtils.findMergedAnnotation(method, MemexAccess.class);
    if (access.value() == MemexOperation.WRITE && metadata.exposure() == McpExposure.READ_ONLY) {
      throw new IllegalStateException("Write operations cannot use READ_ONLY MCP exposure: " + method);
    }
    if (access.value() == MemexOperation.READ && metadata.exposure() == McpExposure.READ_WRITE) {
      throw new IllegalStateException("READ_WRITE MCP exposure requires WRITE access classification: " + method);
    }
    if (metadata.description().isBlank()) {
      throw new IllegalStateException("@McpEndpoint description must not be blank: " + method);
    }
      boolean dynamicStringBody = java.util.Arrays.stream(method.getParameters())
          .anyMatch(parameter -> parameter.isAnnotationPresent(RequestBody.class)
              && parameter.getType() == String.class);
      if (metadata.exposure() != McpExposure.NOT_EXPOSED && dynamicStringBody
          && metadata.requestSchema().isBlank()) {
      throw new IllegalStateException("Dynamic JSON request bodies exposed to MCP require @McpEndpoint.requestSchema: " + method);
    }
    if (!metadata.requestSchema().isBlank()) {
      try {
        JsonNode requestSchema = objectMapper.readTree(metadata.requestSchema());
        if (!requestSchema.isObject() || !"object".equals(requestSchema.path("type").asText())) {
          throw new IllegalStateException("@McpEndpoint.requestSchema must be a JSON Schema object: " + method);
        }
      } catch (IOException e) {
        throw new IllegalStateException("Invalid @McpEndpoint.requestSchema on " + method, e);
      }
    }
    if (!metadata.responseSchema().isBlank()) {
      try {
        JsonNode responseSchema = objectMapper.readTree(metadata.responseSchema());
        if (!responseSchema.isObject() || !responseSchema.has("type")) {
          throw new IllegalStateException("@McpEndpoint.responseSchema must be a JSON Schema object: " + method);
        }
      } catch (IOException e) {
        throw new IllegalStateException("Invalid @McpEndpoint.responseSchema on " + method, e);
      }
    }

    List<String> methods = mapping.getMethodsCondition().getMethods().stream()
        .map(RequestMethod::name).sorted().toList();
    if (methods.isEmpty()) {
      throw new IllegalStateException("API endpoint must declare an HTTP method: " + method);
    }
    for (String path : patterns) {
      for (String httpMethod : methods) {
        String key = httpMethod + " " + path;
        String toolName = toToolName(httpMethod, path);
        discovered.put(key, new DiscoveredEndpoint(key, toolName, path, httpMethod, handler, metadata));
      }
    }
  }

  public List<ObjectNode> tools() {
    return tools(null, new MemexSecurity(false));
  }

  public List<ObjectNode> tools(String authorization, MemexSecurity security) {
    MemexRole role = security.isEnabled() ? security.roleForAuthorization(authorization) : MemexRole.READ_WRITE;
    if (role == null) return List.of();
    List<ObjectNode> discoveredTools = new java.util.ArrayList<>(endpoints.values().stream()
        .filter(endpoint -> isAvailable(endpoint, role))
        .sorted(Comparator.comparing(DiscoveredEndpoint::toolName))
        .map(this::toolSchema)
        .toList());
    List<String> entities = entityMetadata().stream().map(entity -> entity.path("name").asText()).toList();
    if (!entities.isEmpty()) {
      discoveredTools.add(listEntitiesTool());
      discoveredTools.add(describeEntityTool(entities));
    }
    return discoveredTools;
  }

  public JsonNode listEntities() {
    ObjectNode result = objectMapper.createObjectNode();
    ArrayNode entities = result.putArray("entities");
    entityMetadata().forEach(entities::add);
    result.put("count", entities.size());
    result.put("note", "Entities are listed when they have at least one operation available to the readOnly role.");
    return result;
  }

  public boolean isReadOnlyTool(String toolName) {
    return isAvailableTool(toolName, null, new MemexSecurity(false));
  }

  public boolean isKnownTool(String toolName) {
    return "describe_entity".equals(toolName) || "list_entities".equals(toolName)
        || endpoints.values().stream().anyMatch(endpoint -> endpoint.toolName().equals(toolName)
            && endpoint.metadata().exposure() != McpExposure.NOT_EXPOSED);
  }

  public boolean isAvailableTool(String toolName, String authorization, MemexSecurity security) {
    MemexRole role = security.isEnabled() ? security.roleForAuthorization(authorization) : MemexRole.READ_WRITE;
    if (role == null) return false;
    if ("describe_entity".equals(toolName) || "list_entities".equals(toolName)) return true;
    return endpoints.values().stream().anyMatch(endpoint -> endpoint.toolName().equals(toolName)
        && isAvailable(endpoint, role));
  }

  private boolean isAvailable(DiscoveredEndpoint endpoint, MemexRole role) {
    if (endpoint.metadata().exposure() == McpExposure.NOT_EXPOSED) return false;
    MemexAccess access = AnnotatedElementUtils.findMergedAnnotation(endpoint.handler().getMethod(), MemexAccess.class);
    boolean requiresWriter = endpoint.metadata().exposure() == McpExposure.READ_WRITE
        || access.value() == MemexOperation.WRITE;
    return !requiresWriter || role == MemexRole.READ_WRITE;
  }

  private ObjectNode listEntitiesTool() {
    ObjectNode tool = objectMapper.createObjectNode();
    tool.put("name", "list_entities");
    tool.put("description", "List the data entities exposed through read-only MCP endpoints. Call this first to discover valid entity names before describe_entity.");
    ObjectNode inputSchema = tool.putObject("inputSchema");
    inputSchema.put("type", "object");
    inputSchema.putObject("properties");
    inputSchema.putArray("required");
    ObjectNode outputSchema = tool.putObject("outputSchema");
    outputSchema.put("type", "object");
    ObjectNode outputProperties = outputSchema.putObject("properties");
    ObjectNode entities = outputProperties.putObject("entities");
    entities.put("type", "array");
    ObjectNode entity = entities.putObject("items");
    entity.put("type", "object");
    ObjectNode entityProperties = entity.putObject("properties");
    entityProperties.putObject("name").put("type", "string");
    entityProperties.putObject("apiPath").put("type", "string");
    ObjectNode readOperations = entityProperties.putObject("readOperations");
    readOperations.put("type", "array");
    readOperations.putObject("items").put("type", "string");
    entityProperties.putObject("exampleAvailable").put("type", "boolean");
    outputProperties.putObject("count").put("type", "integer");
    outputProperties.putObject("note").put("type", "string");
    outputSchema.putArray("required").add("entities").add("count").add("note");
    return tool;
  }

  private List<ObjectNode> entityMetadata() {
    ObjectNode schemas = (ObjectNode) openApiDocument().path("components").path("schemas");
    List<ObjectNode> entities = new java.util.ArrayList<>();
    schemas.fields().forEachRemaining(schemaEntry -> {
      String entityName = schemaEntry.getKey();
      List<DiscoveredEndpoint> entityEndpoints = endpoints.values().stream()
          .filter(endpoint -> isAvailable(endpoint, MemexRole.READ_ONLY))
          .filter(endpoint -> endpointTargetsEntity(endpoint, entityName))
          .toList();
      if (entityEndpoints.isEmpty()) return;

      ObjectNode entity = objectMapper.createObjectNode();
      entity.put("name", entityName);
      String apiPath = entityEndpoints.stream().map(DiscoveredEndpoint::path)
          .map(this::baseApiPath).sorted().findFirst().orElse("");
      entity.put("apiPath", apiPath);
      ArrayNode operations = entity.putArray("readOperations");
      entityEndpoints.stream()
          .filter(endpoint -> isAvailable(endpoint, MemexRole.READ_ONLY))
          .map(DiscoveredEndpoint::toolName).distinct().sorted().forEach(operations::add);
      entity.put("exampleAvailable", entityEndpoints.stream().anyMatch(endpoint ->
          endpoint.httpMethod().equals("POST") && endpoint.path().endsWith("/query")
              && isAvailable(endpoint, MemexRole.READ_ONLY)));
      entities.add(entity);
    });
    entities.sort(Comparator.comparing(entity -> entity.path("name").asText()));
    return entities;
  }

  private boolean endpointTargetsEntity(DiscoveredEndpoint endpoint, String entityName) {
    if (endpoint.metadata().responseSchema().contains("#/components/schemas/" + entityName)) return true;
    java.lang.reflect.Type returnType = endpoint.handler().getMethod().getGenericReturnType();
    return returnType.getTypeName().contains(entityName);
  }

  private String baseApiPath(String path) {
    String[] segments = path.split("/");
    if (segments.length >= 3 && segments[1].equals("api")) return "/api/" + segments[2];
    return path;
  }

  public JsonNode describeEntity(String entityName, String authorization) throws Exception {
    return describeEntity(entityName, authorization, null, new MemexSecurity(false));
  }

  private JsonNode describeEntity(String entityName, String authorization, String actingUser,
      MemexSecurity security) throws Exception {
    ObjectNode schemas = (ObjectNode) openApiDocument().path("components").path("schemas");
    JsonNode schema = schemas.get(entityName);
    if (schema == null) {
      throw new IllegalArgumentException("Unknown entity '" + entityName + "'. Available entities: "
          + String.join(", ", entityNames(schemas)));
    }
    ObjectNode result = objectMapper.createObjectNode();
    result.put("entity", entityName);
    result.set("schema", schema.deepCopy());
    ArrayNode fields = result.putArray("fields");
    JsonNode properties = schema.path("properties");
    properties.fields().forEachRemaining(field -> {
      ObjectNode description = fields.addObject();
      description.put("name", field.getKey());
      description.set("schema", field.getValue().deepCopy());
    });
    result.put("note", "Use these model/JSON field names when constructing filters and projections. "
        + "Flexible payload fields may also exist; they are not fully represented by the declared model schema.");
    DiscoveredEndpoint sampleQuery = findQueryEndpoint(entityName);
    if (sampleQuery == null) {
      result.putNull("exampleRecord");
      result.put("exampleRecordNote", "No matching bounded query endpoint is available for this entity.");
    } else {
      ObjectNode sampleArguments = objectMapper.createObjectNode();
      sampleArguments.set("filter", objectMapper.createObjectNode());
      sampleArguments.put("limit", 5);
      JsonNode records = callTool(sampleQuery.toolName(), sampleArguments, authorization, actingUser, security);
      JsonNode exampleRecord = chooseRandomExample(records);
      if (!exampleRecord.isNull()) {
        result.set("exampleRecord", exampleRecord);
        result.put("exampleRecordNote", "One record selected at random from a bounded sample of at most five "
            + "records returned by the entity's read-only query endpoint. Values show observed representation, "
            + "not a complete set of allowed values.");
      } else {
        result.putNull("exampleRecord");
        result.put("exampleRecordNote", "The bounded query returned no records; the entity may be empty.");
      }
    }
    return result;
  }

  JsonNode chooseRandomExample(JsonNode records) {
    if (records == null || !records.isArray() || records.isEmpty()) return objectMapper.nullNode();
    int sampleCount = Math.min(5, records.size());
    int chosen = java.util.concurrent.ThreadLocalRandom.current().nextInt(sampleCount);
    return records.get(chosen).deepCopy();
  }

  private DiscoveredEndpoint findQueryEndpoint(String entityName) {
    return endpoints.values().stream()
        .filter(endpoint -> endpoint.metadata().exposure() == McpExposure.READ_ONLY)
        .filter(endpoint -> "POST".equals(endpoint.httpMethod()))
        .filter(endpoint -> endpoint.path().endsWith("/query"))
        .filter(endpoint -> endpoint.metadata().responseSchema()
            .contains("#/components/schemas/" + entityName))
        .findFirst()
        .orElse(null);
  }

  private ObjectNode describeEntityTool(List<String> entityNames) {
    ObjectNode tool = objectMapper.createObjectNode();
    tool.put("name", "describe_entity");
    tool.put("description", "Describe an entity's runtime model schema and field names. Call this before building a query when you need to discover fields. Available entities: "
        + String.join(", ", entityNames));
    ObjectNode inputSchema = tool.putObject("inputSchema");
    inputSchema.put("type", "object");
    ObjectNode properties = inputSchema.putObject("properties");
    ObjectNode entity = properties.putObject("entity");
    entity.put("type", "string");
    ArrayNode enumValues = entity.putArray("enum");
    entityNames.forEach(enumValues::add);
    inputSchema.putArray("required").add("entity");
    ObjectNode outputSchema = objectMapper.createObjectNode();
    outputSchema.put("type", "object");
    ObjectNode outputProperties = outputSchema.putObject("properties");
    outputProperties.putObject("entity").put("type", "string");
    outputProperties.putObject("schema").put("type", "object");
    ObjectNode fields = outputProperties.putObject("fields");
    fields.put("type", "array");
    ObjectNode fieldItem = fields.putObject("items");
    fieldItem.put("type", "object");
    ObjectNode fieldProperties = fieldItem.putObject("properties");
    fieldProperties.putObject("name").put("type", "string");
    fieldProperties.putObject("schema").put("type", "object");
    outputProperties.putObject("note").put("type", "string");
    ArrayNode exampleTypes = outputProperties.putObject("exampleRecord").putArray("type");
    exampleTypes.add("object").add("null");
    outputProperties.putObject("exampleRecordNote").put("type", "string");
    outputSchema.putArray("required").add("entity").add("schema").add("fields").add("note")
        .add("exampleRecordNote");
    tool.set("outputSchema", outputSchema);
    return tool;
  }

  private JsonNode inlineComponentReferences(JsonNode schema, JsonNode components, Set<String> resolving) {
    if (schema.isObject()) {
      JsonNode reference = schema.get("$ref");
      if (reference != null && reference.isTextual()) {
        String ref = reference.asText();
        if (!ref.startsWith("#/components/schemas/")) {
          throw new IllegalStateException("Unsupported MCP output schema reference: " + ref);
        }
        String componentName = ref.substring("#/components/schemas/".length());
        JsonNode component = components.get(componentName);
        if (component == null) {
          throw new IllegalStateException("Unresolved MCP output schema reference: " + ref);
        }
        if (!resolving.add(ref)) {
          ObjectNode recursive = objectMapper.createObjectNode();
          recursive.put("type", "object");
          recursive.put("description", "Recursive model reference to " + componentName);
          recursive.put("additionalProperties", true);
          return recursive;
        }
        JsonNode resolved = inlineComponentReferences(component, components, resolving);
        resolving.remove(ref);
        return resolved;
      }
      ObjectNode resolved = objectMapper.createObjectNode();
      schema.fields().forEachRemaining(field -> resolved.set(field.getKey(),
          inlineComponentReferences(field.getValue(), components, resolving)));
      return resolved;
    }
    if (schema.isArray()) {
      ArrayNode resolved = objectMapper.createArrayNode();
      schema.forEach(element -> resolved.add(inlineComponentReferences(element, components, resolving)));
      return resolved;
    }
    return schema.deepCopy();
  }

  private ObjectNode mcpOutputSchema(JsonNode endpointSchema, JsonNode components) {
    JsonNode inline = inlineComponentReferences(endpointSchema, components, new java.util.HashSet<>());
    if ("array".equals(inline.path("type").asText())) {
      allowNullModelProperties(inline.path("items"));
      ObjectNode wrapped = objectMapper.createObjectNode();
      wrapped.put("type", "object");
      wrapped.putObject("properties").set("records", inline);
      wrapped.putArray("required").add("records");
      return wrapped;
    }
    if (!(inline instanceof ObjectNode)) {
      throw new IllegalStateException("MCP output schemas must have an object root: " + inline);
    }
    allowNullModelProperties(inline);
    return (ObjectNode) inline;
  }

  /**
   * MCP read endpoints may return partial projections. Spring's object mapper
   * represents fields not included in the projection as null, so the advertised
   * JSON Schema must allow null for model properties even when their Java type
   * is normally non-nullable.
   */
  private void allowNullModelProperties(JsonNode schema) {
    if (!(schema instanceof ObjectNode objectSchema)) return;

    JsonNode properties = objectSchema.get("properties");
    if (properties instanceof ObjectNode objectProperties) {
      objectProperties.fields().forEachRemaining(field -> {
        JsonNode propertySchema = field.getValue();
        allowNullType(propertySchema);
        allowNullModelProperties(propertySchema);
      });
    }

    JsonNode items = objectSchema.get("items");
    if (items != null) allowNullModelProperties(items);
  }

  private void allowNullType(JsonNode schema) {
    if (!(schema instanceof ObjectNode objectSchema)) return;
    JsonNode type = objectSchema.get("type");
    if (type == null || type.isNull()) return;

    if (type.isTextual()) {
      if (!"null".equals(type.asText())) {
        ArrayNode types = objectMapper.createArrayNode();
        types.add(type.asText());
        types.add("null");
        objectSchema.set("type", types);
      }
    } else if (type.isArray()) {
      boolean hasNull = false;
      for (JsonNode candidate : type) {
        if (candidate.isTextual() && "null".equals(candidate.asText())) {
          hasNull = true;
          break;
        }
      }
      if (!hasNull) ((ArrayNode) type).add("null");
    }
  }

  private List<String> entityNames(ObjectNode schemas) {
    List<String> names = new java.util.ArrayList<>();
    schemas.fieldNames().forEachRemaining(names::add);
    return names;
  }

  public ObjectNode openApiDocument() {
    ObjectNode openApi = objectMapper.createObjectNode();
    openApi.put("openapi", "3.1.0");
    ObjectNode info = openApi.putObject("info");
    info.put("title", "Memex API");
    info.put("version", "runtime");
    info.put("description", "Generated from registered Spring MVC routes and @McpEndpoint metadata.");
    ObjectNode paths = openApi.putObject("paths");
    ObjectNode componentSchemas = openApi.putObject("components").putObject("schemas");
    Set<Class<?>> modelTypes = new java.util.HashSet<>();
    for (DiscoveredEndpoint endpoint : endpoints.values()) {
      Class<?> returnType = endpoint.handler().getMethod().getReturnType();
      if (ResponseEntity.class.isAssignableFrom(returnType)
          && endpoint.handler().getMethod().getGenericReturnType() instanceof java.lang.reflect.ParameterizedType response) {
        java.lang.reflect.Type bodyType = response.getActualTypeArguments()[0];
        if (bodyType instanceof java.lang.reflect.ParameterizedType nested) {
          for (java.lang.reflect.Type nestedType : nested.getActualTypeArguments()) {
            if (nestedType instanceof Class<?> nestedClass && isMemexModel(nestedClass)) modelTypes.add(nestedClass);
          }
        } else if (bodyType instanceof Class<?> bodyClass && isMemexModel(bodyClass)) {
          modelTypes.add(bodyClass);
        }
      }
    }
    modelTypes.forEach(modelType -> componentSchemas.set(modelType.getSimpleName(), typeSchema(modelType, 0)));
    for (DiscoveredEndpoint endpoint : endpoints.values()) {
      String responseSchema = endpoint.metadata().responseSchema();
      if (responseSchema.isBlank()) continue;
      try {
        JsonNode schema = objectMapper.readTree(responseSchema);
        collectSchemaReferences(schema).forEach(reference -> {
          String modelName = reference.substring(reference.lastIndexOf('/') + 1);
          if (componentSchemas.has(modelName)) return;
          String modelPackage = endpoint.handler().getBeanType().getPackageName().replace(".controller", ".model");
          try {
            Class<?> modelType = Class.forName(modelPackage + "." + modelName);
            componentSchemas.set(modelName, typeSchema(modelType, 0));
          } catch (ClassNotFoundException ignored) {
            // External or explicitly supplied schemas may refer to components not represented by Java models.
          }
        });
      } catch (IOException e) {
        throw new IllegalStateException("Invalid response schema on " + endpoint.key(), e);
      }
    }
    endpoints.values().stream().sorted(Comparator.comparing(DiscoveredEndpoint::path))
        .forEach(endpoint -> {
          String openApiPath = endpoint.path().replaceAll("\\{([^}:]+):[^}]+}", "{$1}");
          ObjectNode pathNode = paths.with(openApiPath);
          ObjectNode operation = pathNode.putObject(endpoint.httpMethod().toLowerCase());
          operation.put("operationId", endpoint.toolName());
          operation.put("summary", endpoint.metadata().description());
          operation.put("x-mcp-exposure", endpoint.metadata().exposure().name());
          operation.put("x-memex-access", AnnotatedElementUtils
              .findMergedAnnotation(endpoint.handler().getMethod(), MemexAccess.class).value().name());
          operation.put("description", endpoint.metadata().description());
          if (!endpoint.metadata().requestSchema().isBlank()) {
            try {
              operation.set("x-mcp-request-schema", objectMapper.readTree(endpoint.metadata().requestSchema()));
            } catch (IOException e) {
              throw new IllegalStateException("Invalid request schema on " + endpoint.key(), e);
            }
          }
          if (!endpoint.metadata().responseSchema().isBlank()) {
            try {
              operation.set("x-mcp-response-schema", objectMapper.readTree(endpoint.metadata().responseSchema()));
            } catch (IOException e) {
              throw new IllegalStateException("Invalid response schema on " + endpoint.key(), e);
            }
          }
          ArrayNode parameters = operation.putArray("parameters");
          Parameter[] handlerParameters = endpoint.handler().getMethod().getParameters();
          for (Parameter handlerParameter : handlerParameters) {
            if (handlerParameter.isAnnotationPresent(RequestBody.class)
                || jakarta.servlet.http.HttpServletRequest.class.isAssignableFrom(handlerParameter.getType())) continue;
            ObjectNode parameter = parameters.addObject();
            parameter.put("name", parameterName(handlerParameter, endpoint));
            parameter.put("in", handlerParameter.isAnnotationPresent(PathVariable.class) ? "path" : "query");
            RequestParam requestParam = handlerParameter.getAnnotation(RequestParam.class);
            parameter.put("required", handlerParameter.isAnnotationPresent(PathVariable.class)
                || (requestParam != null && requestParam.required()));
            parameter.set("schema", typeSchema(handlerParameter.getType(), 0));
          }
          for (Parameter handlerParameter : handlerParameters) {
            if (handlerParameter.isAnnotationPresent(RequestBody.class)) {
              ObjectNode requestBody = operation.putObject("requestBody");
              requestBody.put("required", handlerParameter.getAnnotation(RequestBody.class).required());
              requestBody.putObject("content").putObject("application/json")
                  .set("schema", endpointBodySchema(endpoint, handlerParameter.getType()));
              break;
            }
          }
          ObjectNode response = operation.putObject("responses").putObject("200");
          response.put("description", "Successful response");
          ObjectNode content = response.putObject("content");
          boolean streaming = endpoint.handler().getMethod().getGenericReturnType().getTypeName()
              .contains("StreamingResponseBody");
          ObjectNode schema = content.putObject(streaming ? "application/x-ndjson" : "application/json")
              .putObject("schema");
          Class<?> responseType = endpoint.handler().getMethod().getReturnType();
          JavaType responseJavaType = objectMapper.constructType(responseType);
          if (ResponseEntity.class.isAssignableFrom(responseType)
              && endpoint.handler().getMethod().getGenericReturnType() instanceof java.lang.reflect.ParameterizedType generic) {
            java.lang.reflect.Type bodyType = generic.getActualTypeArguments()[0];
            responseJavaType = objectMapper.constructType(bodyType);
            responseType = responseJavaType.getRawClass();
          }
          if (streaming) {
            schema.put("type", "string");
            schema.put("description", "Newline-delimited JSON stream; MCP result capped at 256 KiB.");
          } else if (responseType == String.class) {
            schema.put("description", "JSON-encoded response produced by the endpoint.");
            schema.setAll(typeSchema(objectMapper.constructType(Object.class), 0));
          } else {
            schema.setAll(typeSchema(responseJavaType, 0));
          }
        });
    return openApi;
  }

  public JsonNode callTool(String toolName, JsonNode arguments, String authorization) throws Exception {
    return callTool(toolName, arguments, authorization, null, new MemexSecurity(false));
  }

  public JsonNode callTool(String toolName, JsonNode arguments, String authorization,
      String actingUser, MemexSecurity security) throws Exception {
    if ("list_entities".equals(toolName)) return listEntities();
    if ("describe_entity".equals(toolName)) {
      String entity = arguments == null ? "" : arguments.path("entity").asText();
      if (entity.isBlank()) throw new IllegalArgumentException("Required argument 'entity' is missing");
      return describeEntity(entity, authorization, actingUser, security);
    }
    DiscoveredEndpoint endpoint = endpoints.values().stream()
        .filter(candidate -> candidate.toolName().equals(toolName))
        .filter(candidate -> candidate.metadata().exposure() != McpExposure.NOT_EXPOSED)
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Unknown or unavailable MCP tool: " + toolName));

    JsonNode args = arguments == null ? objectMapper.createObjectNode() : arguments;
    validateMcpArguments(endpoint, args);
    String url = buildUrl(endpoint, args);
    Object body = null;
    if (endpoint.handler().getMethod().getParameters().length > 0) {
      for (Parameter parameter : endpoint.handler().getMethod().getParameters()) {
        if (parameter.isAnnotationPresent(RequestBody.class)) {
          JsonNode bodyNode = args.get("body");
          if (bodyNode == null) {
            ObjectNode flattenedBody = objectMapper.createObjectNode();
            for (var fields = args.fields(); fields.hasNext();) {
              var field = fields.next();
              boolean routingParameter = java.util.Arrays.stream(endpoint.handler().getMethod().getParameters())
                  .filter(candidate -> candidate.isAnnotationPresent(PathVariable.class)
                      || candidate.isAnnotationPresent(RequestParam.class))
                  .anyMatch(candidate -> parameterName(candidate, endpoint).equals(field.getKey()));
              if (!routingParameter) flattenedBody.set(field.getKey(), field.getValue());
            }
            bodyNode = flattenedBody;
          }
          if (bodyNode != null && !bodyNode.isNull()) {
            if (parameter.getType() == String.class) {
              String rawJson = bodyNode.isTextual() ? bodyNode.asText() : bodyNode.toString();
              body = rawJson.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            } else if (bodyNode.isObject()) {
              body = (ObjectNode) bodyNode;
            } else {
              body = objectMapper.convertValue(bodyNode, parameter.getType());
            }
          }
          break;
        }
      }
    }
    var request = restClient.method(HttpMethod.valueOf(endpoint.httpMethod()))
        .uri(url)
        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
        .accept(org.springframework.http.MediaType.APPLICATION_JSON, org.springframework.http.MediaType.ALL);
    if (authorization != null && !authorization.isBlank()) request.header("Authorization", authorization);
    if (actingUser != null && !actingUser.isBlank()) request.header(MemexSecurity.ACTING_USER_HEADER, actingUser);
    if (body != null) request.body(body);
    boolean streamingEndpoint = endpoint.handler().getMethod().getGenericReturnType().getTypeName()
        .contains("StreamingResponseBody");
    return request.exchange((clientRequest, response) -> {
          byte[] bytes = response.getBody().readNBytes(MAX_STREAM_BYTES + 1);
          boolean truncated = bytes.length > MAX_STREAM_BYTES;
          int length = Math.min(bytes.length, MAX_STREAM_BYTES);
          String responseText = new String(bytes, 0, length, java.nio.charset.StandardCharsets.UTF_8);
          if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalArgumentException("Endpoint returned HTTP " + response.getStatusCode().value()
                + ": " + responseText);
          }
          JsonNode payload;
          try {
            payload = responseText.isBlank() ? objectMapper.nullNode() : objectMapper.readTree(responseText);
            if (streamingEndpoint) payload = objectMapper.getNodeFactory().textNode(responseText);
            else if (payload.isTextual()) {
              try {
                payload = objectMapper.readTree(payload.asText());
              } catch (IOException ignoredInnerJson) {
                // Keep a normal text response as text.
              }
            }
          } catch (IOException ignored) {
            payload = objectMapper.getNodeFactory().textNode(responseText);
          }
          if (streamingEndpoint || truncated || response.getHeaders().getContentType() != null
              && response.getHeaders().getContentType().toString().contains("ndjson")) {
            ObjectNode bounded = objectMapper.createObjectNode();
            bounded.set("content", payload);
            bounded.put("contentType", String.valueOf(response.getHeaders().getContentType()));
            bounded.put("truncated", truncated);
            return bounded;
          }
          return payload;
        });
  }

  private void validateMcpArguments(DiscoveredEndpoint endpoint, JsonNode arguments) {
    for (Parameter parameter : endpoint.handler().getMethod().getParameters()) {
      if (jakarta.servlet.http.HttpServletRequest.class.isAssignableFrom(parameter.getType())) continue;
      RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
      if (requestParam == null) continue;
      String name = parameterName(parameter, endpoint);
      JsonNode value = arguments.get(name);
      if (value == null || !value.isNumber()) continue;
      int number = value.asInt();
      if (name.equalsIgnoreCase("size") && (number < 1 || number > 100)) {
        throw new IllegalArgumentException("Argument 'size' must be between 1 and 100 for MCP calls");
      }
      if (name.equalsIgnoreCase("page") && number < 0) {
        throw new IllegalArgumentException("Argument 'page' must be zero or greater");
      }
      if (name.equalsIgnoreCase("skip") && number < 0) {
        throw new IllegalArgumentException("Argument 'skip' must be zero or greater");
      }
      if (name.equalsIgnoreCase("limit") && (number < 1 || number > 1000)) {
        throw new IllegalArgumentException("Argument 'limit' must be between 1 and 1000 for MCP calls");
      }
    }

    if (!endpoint.metadata().requestSchema().isBlank()) {
      JsonNode schema;
      try {
        schema = objectMapper.readTree(endpoint.metadata().requestSchema());
      } catch (IOException e) {
        throw new IllegalStateException("Invalid request schema for " + endpoint.key(), e);
      }
      JsonNode body = arguments.get("body");
      if (body == null) {
        ObjectNode flattened = objectMapper.createObjectNode();
        for (var fields = arguments.fields(); fields.hasNext();) {
          var field = fields.next();
          boolean queryArgument = java.util.Arrays.stream(endpoint.handler().getMethod().getParameters())
              .filter(parameter -> parameter.isAnnotationPresent(RequestParam.class)
                  || parameter.isAnnotationPresent(PathVariable.class))
              .anyMatch(parameter -> parameterName(parameter, endpoint).equals(field.getKey()));
          if (!queryArgument) flattened.set(field.getKey(), field.getValue());
        }
        body = flattened;
      }
      validateJsonSchema(schema, body, "body");
    }
  }

  private void validateJsonSchema(JsonNode schema, JsonNode value, String path) {
    JsonNode required = schema.path("required");
    if (required.isArray()) {
      for (JsonNode name : required) {
        if (value == null || !value.has(name.asText())) {
          throw new IllegalArgumentException("Missing required field: " + path + "." + name.asText());
        }
      }
    }
    JsonNode properties = schema.path("properties");
    if (value != null && value.isObject()) {
      for (var fields = value.fields(); fields.hasNext();) {
        var field = fields.next();
        JsonNode propertySchema = properties.get(field.getKey());
        if (propertySchema == null && schema.path("additionalProperties").isBoolean()
            && !schema.path("additionalProperties").asBoolean()) {
          throw new IllegalArgumentException("Unknown field: " + path + "." + field.getKey());
        }
        if (propertySchema != null) {
          JsonNode enumValues = propertySchema.path("enum");
          boolean enumMatch = false;
          if (enumValues.isArray()) {
            for (JsonNode enumValue : enumValues) {
              if (enumValue.equals(field.getValue())) enumMatch = true;
            }
          }
          if (enumValues.isArray() && !enumMatch) {
            throw new IllegalArgumentException("Invalid value for " + path + "." + field.getKey());
          }
          if (field.getValue().isNumber()) {
            JsonNode minimum = propertySchema.get("minimum");
            JsonNode maximum = propertySchema.get("maximum");
            if (minimum != null && field.getValue().decimalValue().compareTo(minimum.decimalValue()) < 0) {
              throw new IllegalArgumentException(path + "." + field.getKey() + " is below its minimum");
            }
            if (maximum != null && field.getValue().decimalValue().compareTo(maximum.decimalValue()) > 0) {
              throw new IllegalArgumentException(path + "." + field.getKey() + " exceeds its maximum");
            }
          }
          validateJsonSchema(propertySchema, field.getValue(), path + "." + field.getKey());
        }
      }
    }
  }

  private String buildUrl(DiscoveredEndpoint endpoint, JsonNode args) {
    String path = endpoint.path();
    Map<String, Object> pathVariables = new LinkedHashMap<>();
    for (Parameter parameter : endpoint.handler().getMethod().getParameters()) {
      if (jakarta.servlet.http.HttpServletRequest.class.isAssignableFrom(parameter.getType())) continue;
      PathVariable pathVariable = parameter.getAnnotation(PathVariable.class);
      if (pathVariable == null) continue;
      String name = parameterName(parameter, endpoint);
      JsonNode value = args.get(name);
      if (value == null || value.isNull()) throw new IllegalArgumentException("Missing required argument: " + name);
      path = path.replaceAll("\\{" + java.util.regex.Pattern.quote(name) + "(?::[^}]+)?}", "{" + name + "}");
      pathVariables.put(name, value.asText());
    }
    int port = environment.getProperty("local.server.port", Integer.class,
        environment.getProperty("server.port", Integer.class, 8080));
    String contextPath = environment.getProperty("server.servlet.context-path", "");
    UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl("http://127.0.0.1:" + port)
        .path(contextPath).path(path);
    for (Parameter parameter : endpoint.handler().getMethod().getParameters()) {
      if (jakarta.servlet.http.HttpServletRequest.class.isAssignableFrom(parameter.getType())) continue;
      RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
      if (requestParam == null) continue;
      String name = annotationName(requestParam.name(), requestParam.value(), parameter.getName());
      JsonNode value = args.get(name);
      if (value != null && !value.isNull()) {
        if (value.isValueNode()) builder.queryParam(name, value.asText());
        else builder.queryParam(name, value.toString());
      } else if (requestParam.required()
          && requestParam.defaultValue().equals(ValueConstants.DEFAULT_NONE)) {
        throw new IllegalArgumentException("Missing required argument: " + name);
      }
    }
    return builder.buildAndExpand(pathVariables).encode().toUriString();
  }

  private ObjectNode toolSchema(DiscoveredEndpoint endpoint) {
    ObjectNode tool = objectMapper.createObjectNode();
    tool.put("name", endpoint.toolName());
    String description = endpoint.metadata().description();
      if (endpoint.metadata().exposure() != McpExposure.NOT_EXPOSED
        && (endpoint.toolName().endsWith("_query") || endpoint.toolName().endsWith("_byexample"))) {
      description += " Call describe_entity first to inspect available fields and schema.";
    }
    tool.put("description", description + (AnnotatedElementUtils.findMergedAnnotation(
        endpoint.handler().getMethod(), MemexAccess.class).value() == MemexOperation.WRITE
            ? " Requires the readWrite role." : "") + " (HTTP "
        + endpoint.httpMethod() + " " + endpoint.path() + ")");
    tool.set("inputSchema", parameterSchema(endpoint));
    if (!endpoint.metadata().responseSchema().isBlank()) {
      try {
        JsonNode responseSchema = objectMapper.readTree(endpoint.metadata().responseSchema());
        JsonNode components = openApiDocument().path("components").path("schemas");
        tool.set("outputSchema", mcpOutputSchema(responseSchema, components));
      } catch (IOException e) {
        throw new IllegalStateException("Invalid MCP output schema on " + endpoint.key(), e);
      }
    }
    return tool;
  }

  private ObjectNode parameterSchema(DiscoveredEndpoint endpoint) {
    ObjectNode schema = objectMapper.createObjectNode();
    schema.put("type", "object");
    ObjectNode properties = schema.putObject("properties");
    ArrayNode required = schema.putArray("required");
    for (Parameter parameter : endpoint.handler().getMethod().getParameters()) {
      if (jakarta.servlet.http.HttpServletRequest.class.isAssignableFrom(parameter.getType())) continue;
      String name = parameterName(parameter, endpoint);
      ObjectNode property;
      if (parameter.isAnnotationPresent(RequestBody.class)
          && parameter.getType() != String.class
          && !Map.class.isAssignableFrom(parameter.getType())) {
        ObjectNode typedBodySchema = endpointBodySchema(endpoint, parameter.getType());
        JsonNode typedBodyProperties = typedBodySchema.get("properties");
        if (typedBodyProperties != null && typedBodyProperties.isObject()) {
          typedBodyProperties.fields().forEachRemaining(field -> properties.set(field.getKey(), field.getValue().deepCopy()));
          JsonNode typedRequired = typedBodySchema.get("required");
          if (typedRequired != null && typedRequired.isArray()) typedRequired.forEach(required::add);
          continue;
        }
      }
      if (parameter.isAnnotationPresent(RequestBody.class)) {
        property = endpointBodySchema(endpoint, parameter.getType());
        JsonNode bodyProperties = property.get("properties");
        if (bodyProperties != null && bodyProperties.isObject()) {
          bodyProperties.fields().forEachRemaining(field -> properties.set(field.getKey(), field.getValue().deepCopy()));
          JsonNode bodyRequired = property.get("required");
          if (bodyRequired != null && bodyRequired.isArray()) bodyRequired.forEach(required::add);
          if (parameter.getAnnotation(RequestBody.class).required()
              && (bodyRequired == null || !bodyRequired.isArray() || bodyRequired.isEmpty())) {
            schema.put("x-request-body-required", true);
          }
          continue;
        }
        name = "body";
        if (parameter.getAnnotation(RequestBody.class).required()) required.add(name);
      } else {
        property = typeSchema(parameter.getType(), 0);
        RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
        if (requestParam != null && !requestParam.defaultValue().equals(ValueConstants.DEFAULT_NONE)) {
          property.put("default", requestParam.defaultValue());
        } else if (parameter.isAnnotationPresent(PathVariable.class)
            || requestParam == null || requestParam.required()) {
          required.add(name);
        }
      }
      properties.set(name, property);
    }
    return schema;
  }

  private ObjectNode typeSchema(Class<?> type, int depth) {
    return typeSchema(objectMapper.constructType(type), depth);
  }

  private ObjectNode typeSchema(JavaType javaType, int depth) {
    Class<?> type = javaType.getRawClass();
    ObjectNode schema = objectMapper.createObjectNode();
    if (depth > 4) {
      schema.put("type", "object");
      return schema;
    }
    if (type == JsonNode.class || type.getName().startsWith("com.fasterxml.jackson.databind.node.")) {
      schema.put("type", "object");
      schema.put("additionalProperties", true);
    } else if (type == String.class || type.isEnum() || type.getName().startsWith("java.time.")) schema.put("type", "string");
    else if (type == boolean.class || type == Boolean.class) schema.put("type", "boolean");
    else if (type == double.class || type == Double.class || type == float.class || type == Float.class
        || type == java.math.BigDecimal.class) schema.put("type", "number");
    else if (Number.class.isAssignableFrom(type) || type.isPrimitive()) schema.put("type", "integer");
    else if (javaType.isArrayType() || javaType.isCollectionLikeType()) {
      schema.put("type", "array");
      schema.set("items", typeSchema(javaType.getContentType(), depth + 1));
    } else if (Map.class.isAssignableFrom(type) || type == Object.class) {
      schema.put("type", "object");
      schema.put("additionalProperties", true);
    } else if (type.getName().startsWith("java.")) {
      schema.put("type", "object");
    } else {
      schema.put("type", "object");
      ObjectNode properties = schema.putObject("properties");
      objectMapper.getSerializationConfig().introspect(objectMapper.constructType(type))
          .findProperties().forEach(property -> properties.set(property.getName(),
              typeSchema(property.getPrimaryType(), depth + 1)));
      if (type.getName().startsWith("com.johnlpage.memex.")
          && objectMapper.getSerializationConfig().introspect(objectMapper.constructType(type))
              .findProperties().stream().anyMatch(property -> property.getName().equals("payload"))) {
        schema.put("additionalProperties", true);
        schema.put("x-schema-note", "Model captures unmodeled fields in a flexible payload map.");
      }
    }
    if (type.isEnum()) {
      ArrayNode values = schema.putArray("enum");
      for (Object constant : type.getEnumConstants()) values.add(constant.toString());
    }
    return schema;
  }

  private ObjectNode endpointBodySchema(DiscoveredEndpoint endpoint, Class<?> bodyType) {
    String requestSchema = endpoint.metadata().requestSchema();
    if (!requestSchema.isBlank()) {
      try {
        JsonNode node = objectMapper.readTree(requestSchema);
        if (node instanceof ObjectNode objectNode) return objectNode;
      } catch (IOException e) {
        throw new IllegalStateException("Invalid @McpEndpoint requestSchema on " + endpoint.key(), e);
      }
    }
    return bodySchema(bodyType);
  }

  private boolean isMemexModel(Class<?> type) {
    return type.getName().startsWith("com.johnlpage.memex.")
        && !type.getName().contains("generics.")
        && !type.getName().contains("mcp.");
  }

  private List<String> collectSchemaReferences(JsonNode schema) {
    List<String> references = new java.util.ArrayList<>();
    if (schema.isObject()) {
      JsonNode reference = schema.get("$ref");
      if (reference != null && reference.isTextual()) references.add(reference.asText());
      schema.elements().forEachRemaining(child -> references.addAll(collectSchemaReferences(child)));
    } else if (schema.isArray()) {
      schema.elements().forEachRemaining(child -> references.addAll(collectSchemaReferences(child)));
    }
    return references;
  }

  private ObjectNode bodySchema(Class<?> type) {
    if (type == String.class) return typeSchema(Map.class, 0);
    return typeSchema(type, 0);
  }

  private String parameterName(Parameter parameter) {
    PathVariable pathVariable = parameter.getAnnotation(PathVariable.class);
    if (pathVariable != null) return annotationName(pathVariable.name(), pathVariable.value(), parameter.getName());
    RequestParam requestParam = parameter.getAnnotation(RequestParam.class);
    if (requestParam != null) return annotationName(requestParam.name(), requestParam.value(), parameter.getName());
    if (parameter.isAnnotationPresent(RequestBody.class)) return "body";
    return parameter.getName();
  }

  private String parameterName(Parameter parameter, DiscoveredEndpoint endpoint) {
    PathVariable pathVariable = parameter.getAnnotation(PathVariable.class);
    if (pathVariable != null) {
      if (!pathVariable.name().isBlank()) return pathVariable.name();
      if (!pathVariable.value().isBlank()) return pathVariable.value();
      java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\\{([^}:]+)(?::[^}]+)?}")
          .matcher(endpoint.path());
      List<String> names = new java.util.ArrayList<>();
      while (matcher.find()) names.add(matcher.group(1));
      int index = 0;
      for (Parameter candidate : endpoint.handler().getMethod().getParameters()) {
        if (!candidate.isAnnotationPresent(PathVariable.class)) continue;
        if (candidate.equals(parameter)) return index < names.size() ? names.get(index) : parameter.getName();
        index++;
      }
    }
    return parameterName(parameter);
  }

  private String annotationName(String name, String value, String fallback) {
    if (!name.isBlank()) return name;
    if (!value.isBlank()) return value;
    return fallback;
  }

  private String toToolName(String method, String path) {
    String normalized = path.replaceAll("\\{([^}:]+)(:[^}]+)?}", "$1")
        .replaceAll("[^A-Za-z0-9]+", "_").replaceAll("^_+|_+$", "");
    return (method + "_" + normalized).toLowerCase();
  }

  private record DiscoveredEndpoint(
      String key, String toolName, String path, String httpMethod,
      HandlerMethod handler, McpEndpoint metadata) {}

}
