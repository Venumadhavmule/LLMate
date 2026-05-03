package com.llmate.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Tool/function calling registry for LLMate.
 *
 * <p>
 * Registers named functions that can be invoked by LLM providers
 * supporting tool calling (OpenAI, Anthropic, Mistral, etc.).
 *
 * <p>
 * Tools are registered as {@code Function<String, String>} — input is
 * a JSON string of arguments, output is the function result as a string.
 *
 * <p>
 * Usage:
 * 
 * <pre>
 * toolService.register("get_weather", "Get current weather", args -> {
 *   var city = new ObjectMapper().readTree(args).get("city").asText();
 *   return "{\"temp\": 22, \"unit\": \"celsius\"}";
 * });
 * </pre>
 */
@Service
public class LlmToolCallingService {

  private static final Logger log = LoggerFactory.getLogger(LlmToolCallingService.class);

  private final Map<String, ToolDefinition> tools = new ConcurrentHashMap<>();

  public LlmToolCallingService() {
    log.info("LLMate >> Tool calling service ready");
  }

  /**
   * Register a tool function.
   *
   * @param name        unique tool name (e.g. "get_weather")
   * @param description human-readable description for the LLM
   * @param function    function that takes JSON args and returns result
   */
  public void register(String name, String description, Function<String, String> function) {
    tools.put(name, new ToolDefinition(name, description, function));
    log.info("LLMate [OK] Registered tool: {}", name);
  }

  /**
   * Execute a registered tool.
   *
   * @param name tool name
   * @param args JSON string of arguments
   * @return tool result as string
   */
  public String execute(String name, String args) {
    ToolDefinition tool = tools.get(name);
    if (tool == null) {
      throw new IllegalArgumentException("Unknown tool: " + name);
    }
    log.debug("Tool > executing: {} with args: {}", name, args);
    String result = tool.function().apply(args);
    log.debug("Tool [OK] result from {}: {}", name, result);
    return result;
  }

  /**
   * Check if a tool is registered.
   */
  public boolean hasTools() {
    return !tools.isEmpty();
  }

  /**
   * Get all registered tool names.
   */
  public Set<String> toolNames() {
    return Collections.unmodifiableSet(tools.keySet());
  }

  /**
   * Get tool definitions (for serialization to LLM providers).
   */
  public Map<String, ToolDefinition> allTools() {
    return Collections.unmodifiableMap(tools);
  }

  /**
   * Get stats.
   */
  public Map<String, Object> stats() {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("registeredTools", tools.size());
    s.put("toolNames", tools.keySet());
    return s;
  }

  /**
   * A registered tool definition.
   */
  public record ToolDefinition(String name, String description, Function<String, String> function) {
  }
}
