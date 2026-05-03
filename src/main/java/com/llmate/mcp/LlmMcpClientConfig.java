package com.llmate.mcp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;

/**
 * MCP (Model Context Protocol) client configuration for LLMate.
 *
 * <p>
 * When enabled, LLMate acts as an MCP Client that can connect to
 * external MCP servers and register their tools for use with
 * tool-calling capable LLM providers.
 *
 * <p>
 * Configuration:
 * 
 * <pre>
 * llmate.mcp.enabled=true
 * llmate.mcp.servers[0].name=filesystem
 * llmate.mcp.servers[0].url=http://localhost:3001
 * llmate.mcp.servers[0].transport=sse
 * </pre>
 *
 * <p>
 * MCP Server starters require Spring AI 1.0.0-GA or later.
 * This configuration sets up the client-side infrastructure
 * and will auto-register MCP tools when the full MCP starter
 * dependency is available on the classpath.
 *
 * @since 1.0.0 (MCP full support requires Spring AI GA)
 */
@Configuration
@ConditionalOnProperty(name = "llmate.mcp.enabled", havingValue = "true", matchIfMissing = false)
public class LlmMcpClientConfig {

  private static final Logger log = LoggerFactory.getLogger(LlmMcpClientConfig.class);

  public LlmMcpClientConfig() {
    log.info("LLMate >> MCP client configuration active");
    log.info("LLMate >> MCP: configure servers via llmate.mcp.servers[n].url");
  }

  // MCP client beans will be auto-configured by Spring AI MCP starter
  // when the dependency is on the classpath:
  // spring-ai-starter-mcp-client (requires Spring AI 1.0.0-GA)
  //
  // For Spring AI 1.0.0-M6, MCP support is limited.
  // This config class serves as the integration point.
}
