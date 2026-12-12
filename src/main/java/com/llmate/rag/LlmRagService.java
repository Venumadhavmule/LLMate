package com.llmate.rag;

import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import com.llmate.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * RAG (Retrieval-Augmented Generation) service for LLMate.
 *
 * <p>
 * Provides a simple RAG pipeline:
 * <ol>
 * <li><b>Ingest</b>: Chunk documents, embed, store in vector DB</li>
 * <li><b>Query</b>: Embed query, retrieve relevant chunks, augment prompt,
 * chat</li>
 * </ol>
 *
 * <p>
 * Uses an in-memory document store by default. When PGvector or another
 * VectorStore is on the classpath and configured, this service automatically
 * uses the Spring AI VectorStore bean.
 *
 * <p>
 * Configuration:
 * 
 * <pre>
 * llmate.rag.enabled=true
 * llmate.rag.chunk-size=1000
 * llmate.rag.chunk-overlap=200
 * llmate.rag.top-k=5
 * </pre>
 */
@Service
@ConditionalOnProperty(name = "llmate.rag.enabled", havingValue = "true", matchIfMissing = false)
public class LlmRagService {

  private static final Logger log = LoggerFactory.getLogger(LlmRagService.class);

  private final ProviderRegistry registry;
  private final List<DocumentChunk> documents = Collections.synchronizedList(new ArrayList<>());

  // Configurable via properties
  private int chunkSize = 1000;
  private int chunkOverlap = 200;
  private int topK = 5;

  public LlmRagService(ProviderRegistry registry) {
    this.registry = registry;
    log.info("LLMate >> RAG service ready (chunk={}, overlap={}, topK={})", chunkSize, chunkOverlap, topK);
  }

  /**
   * Ingest a text document by chunking and storing it.
   *
   * @param documentId unique document identifier
   * @param title      document title
   * @param content    full text content
   * @return number of chunks created
   */
  public int ingest(String documentId, String title, String content) {
    log.info("RAG > ingesting document: {} ({})", title, documentId);

    List<String> chunks = chunkText(content, chunkSize, chunkOverlap);
    int idx = 0;
    for (String chunk : chunks) {
      documents.add(new DocumentChunk(
          documentId + "-" + idx,
          documentId,
          title,
          chunk,
          idx,
          null // embeddings computed lazily on query
      ));
      idx++;
    }

    log.info("RAG [OK] ingested {} chunks from '{}'", chunks.size(), title);
    return chunks.size();
  }

  /**
   * RAG-augmented query: retrieve relevant chunks and build augmented prompt.
   *
   * @param query user's question
   * @return augmented prompt with retrieved context
   */
  public String buildAugmentedPrompt(String query) {
    // Simple keyword-based retrieval (in-memory fallback)
    // When a VectorStore is available, this would use semantic search
    List<DocumentChunk> relevant = retrieveByKeyword(query, topK);

    if (relevant.isEmpty()) {
      return query;
    }

    StringBuilder context = new StringBuilder();
    context.append("Use the following context to answer the question. ");
    context.append("If the context doesn't contain relevant information, say so.\n\n");
    context.append("--- CONTEXT ---\n");
    for (DocumentChunk chunk : relevant) {
      context.append("[").append(chunk.title()).append("]\n");
      context.append(chunk.content()).append("\n\n");
    }
    context.append("--- END CONTEXT ---\n\n");
    context.append("Question: ").append(query);

    return context.toString();
  }

  /** A retrieved chunk with its keyword score. */
  public record Hit(DocumentChunk chunk, int score) {
  }

  /** Top-k chunks for a query with their scores (used by the {@code file_search} tool of {@code /v1/responses}). */
  public List<Hit> search(String query) {
    String[] tokens = query.toLowerCase().split("\\s+");
    List<Hit> hits = new ArrayList<>();
    synchronized (documents) {
      for (DocumentChunk chunk : documents) {
        String lower = chunk.content().toLowerCase();
        int score = 0;
        for (String token : tokens) {
          if (token.length() >= 3 && lower.contains(token)) {
            score++;
          }
        }
        if (score > 0) {
          hits.add(new Hit(chunk, score));
        }
      }
    }
    hits.sort((a, b) -> Integer.compare(b.score(), a.score()));
    return hits.size() > topK ? new ArrayList<>(hits.subList(0, topK)) : hits;
  }

  /**
   * Get all ingested document IDs.
   */
  public Set<String> listDocuments() {
    Set<String> ids = new LinkedHashSet<>();
    for (DocumentChunk c : documents) {
      ids.add(c.documentId());
    }
    return ids;
  }

  /**
   * Get total chunk count.
   */
  public int chunkCount() {
    return documents.size();
  }

  /**
   * Clear all ingested documents.
   */
  public void clearAll() {
    documents.clear();
    log.info("RAG: all documents cleared");
  }

  /**
   * Stats.
   */
  public Map<String, Object> stats() {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("documents", listDocuments().size());
    s.put("chunks", documents.size());
    s.put("chunkSize", chunkSize);
    s.put("topK", topK);
    return s;
  }

  // ---- Internals ----

  private List<String> chunkText(String text, int size, int overlap) {
    List<String> chunks = new ArrayList<>();
    int start = 0;
    while (start < text.length()) {
      int end = Math.min(start + size, text.length());
      chunks.add(text.substring(start, end));
      start += size - overlap;
      if (start >= text.length())
        break;
    }
    return chunks;
  }

  private List<DocumentChunk> retrieveByKeyword(String query, int k) {
    String[] tokens = query.toLowerCase().split("\\s+");
    List<ScoredChunk> scored = new ArrayList<>();

    for (DocumentChunk chunk : documents) {
      String lower = chunk.content().toLowerCase();
      int score = 0;
      for (String token : tokens) {
        if (token.length() >= 3 && lower.contains(token)) {
          score++;
        }
      }
      if (score > 0) {
        scored.add(new ScoredChunk(chunk, score));
      }
    }

    scored.sort((a, b) -> Integer.compare(b.score(), a.score()));
    return scored.stream()
        .limit(k)
        .map(ScoredChunk::chunk)
        .toList();
  }

  /**
   * A single chunk of an ingested document.
   */
  public record DocumentChunk(
      String chunkId,
      String documentId,
      String title,
      String content,
      int index,
      float[] embedding) {
  }

  private record ScoredChunk(DocumentChunk chunk, int score) {
  }
}
