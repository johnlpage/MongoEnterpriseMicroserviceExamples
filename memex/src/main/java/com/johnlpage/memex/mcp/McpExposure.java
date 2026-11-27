package com.johnlpage.memex.mcp;

/** Controls whether an HTTP endpoint is available as an MCP tool and which MCP callers can discover it. */
public enum McpExposure {
    READ_ONLY,
    READ_WRITE,
    NOT_EXPOSED
}
