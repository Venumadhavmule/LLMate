package com.llmate.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory chat memory service for LLMate.
 *
 * <p>
 * Stores conversation messages per session ID. Thread-safe.
 * Messages are stored as simple role/content pairs and can be
 * retrieved to prepend to new chat requests for continuity.
 *
 * <p>
 * Configuration:
 * 
 * <pre>
 * llmate.memory.enabled=true
 * llmate.memory.max-messages=50
 * </pre>
 */
@Service
public class LlmChatMemoryService {

  private static final Logger log = LoggerFactory.getLogger(LlmChatMemoryService.class);
  private static final int DEFAULT_MAX_MESSAGES = 50;

  private final ConcurrentHashMap<String, List<MemoryMessage>> sessions = new ConcurrentHashMap<>();
  private final int maxMessages;

  public LlmChatMemoryService() {
    this(DEFAULT_MAX_MESSAGES);
  }

  public LlmChatMemoryService(int maxMessages) {
    this.maxMessages = maxMessages;
    log.info("LLMate >> Chat memory service ready (max={} messages/session)", maxMessages);
  }

  /**
   * Add a message to the session history.
   */
  public void addMessage(String sessionId, String role, String content) {
    sessions.computeIfAbsent(sessionId, k -> Collections.synchronizedList(new ArrayList<>()))
        .add(new MemoryMessage(role, content, System.currentTimeMillis()));

    // Trim to max
    List<MemoryMessage> msgs = sessions.get(sessionId);
    while (msgs.size() > maxMessages) {
      msgs.remove(0);
    }
  }

  /**
   * Retrieve all messages for a session.
   */
  public List<MemoryMessage> getMessages(String sessionId) {
    return sessions.getOrDefault(sessionId, List.of());
  }

  /**
   * Clear a specific session.
   */
  public void clearSession(String sessionId) {
    sessions.remove(sessionId);
    log.debug("Memory: cleared session {}", sessionId);
  }

  /**
   * Clear all sessions.
   */
  public void clearAll() {
    sessions.clear();
    log.info("Memory: all sessions cleared");
  }

  /**
   * Get active session count.
   */
  public int sessionCount() {
    return sessions.size();
  }

  /**
   * Get session statistics.
   */
  public Map<String, Object> stats() {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("activeSessions", sessions.size());
    s.put("maxMessagesPerSession", maxMessages);
    int totalMessages = sessions.values().stream().mapToInt(List::size).sum();
    s.put("totalMessages", totalMessages);
    return s;
  }

  /**
   * A single message stored in memory.
   */
  public record MemoryMessage(String role, String content, long timestamp) {
  }
}
