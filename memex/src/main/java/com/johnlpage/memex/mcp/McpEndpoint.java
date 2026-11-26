package com.johnlpage.memex.mcp;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Human-authored MCP metadata for a Spring MVC endpoint. */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface McpEndpoint {
  McpExposure exposure();

  /** Description shown to MCP clients. Must describe the endpoint's intent and effects. */
  String description();

  /** Optional JSON Schema for dynamic or String request bodies. */
  String requestSchema() default "";

  /** Optional JSON Schema for the structured MCP result after adapter normalization. */
  String responseSchema() default "";
}
