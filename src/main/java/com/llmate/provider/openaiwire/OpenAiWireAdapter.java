package com.llmate.provider.openaiwire;

import com.llmate.exception.LlmException;
import com.llmate.exception.LlmProviderException;
import com.llmate.model.LlmCapability;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmChatResponse;
import com.llmate.model.LlmEmbeddingRequest;
import com.llmate.model.LlmEmbeddingResponse;
import com.llmate.model.LlmStreamChunk;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderClientFactory;
import com.llmate.provider.ProviderErrorClassifier;
import com.llmate.routing.Deployment;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Adapter for provider type {@code openai-passthrough}: one deployment speaking the OpenAI wire format through a plain
 * HTTP client, without Spring AI. Provider id = deployment id, as for the other adapters.
 *
 * <p>Mapped mode only (slice A): chat (blocking and streamed) and embeddings. Raw bodies and the other endpoints
 * come in later slices of the plan.
 */
public class OpenAiWireAdapter implements LlmProviderAdapter {

    private final String id;
    private final String baseUrl;
    private final OpenAiWireClient client;

    public OpenAiWireAdapter(Deployment d, Duration httpTimeout) {
        this(d, httpTimeout, false);
    }

    /** {@code azure}: Azure OpenAI endpoint style ({@code /openai/deployments/{model}}, {@code api-version}, {@code api-key} or Entra bearer). */
    public OpenAiWireAdapter(Deployment d, Duration httpTimeout, boolean azure) {
        this.id = d.id();
        this.baseUrl = d.baseUrl();
        this.client = new OpenAiWireClient(d.baseUrl(), d.apiKey(), d.options().get(Deployment.ORGANIZATION), httpTimeout);
        if (azure) {
            this.client.azure(d.model(), d.options().get(Deployment.API_VERSION),
                    com.llmate.provider.openaicompat.AzureEntraTokenSource.isEntra(d)
                            ? com.llmate.provider.openaicompat.AzureEntraTokenSource.forDeployment(d) : null);
        }
    }

    @Override
    public String providerId() {
        return id;
    }

    @Override
    public String displayName() {
        return "OpenAI wire deployment " + id;
    }

    @Override
    public Set<LlmCapability> capabilities() {
        return Set.of(LlmCapability.CHAT, LlmCapability.STREAMING, LlmCapability.EMBEDDINGS, LlmCapability.IMAGE_GENERATION, LlmCapability.PASSTHROUGH);
    }

    @Override
    public LlmChatResponse chat(LlmChatRequest request) {
        try {
            boolean raw = request.getWireBody() != null;
            String body = OpenAiWireMapper.JSON.writeValueAsString(
                    raw ? OpenAiWireMapper.rawChatBody(request, false) : OpenAiWireMapper.chatBody(request, false));
            HttpResponse<String> r = client.post("/chat/completions", body);
            if (r.statusCode() / 100 != 2) {
                throw OpenAiWireClient.httpError(id, r.statusCode(), r.headers().allValues("retry-after"), r.body());
            }
            Map<String, Object> json = OpenAiWireMapper.JSON.readValue(r.body(), Map.class);
            LlmChatResponse out = OpenAiWireMapper.chatResponse(json, id, request.getModel());
            if (raw) {
                out.setWireBody(json);
            }
            return out;
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw ProviderErrorClassifier.classify(id, e);
        }
    }

    @Override
    public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
        String streamId = UUID.randomUUID().toString();
        return Flux.using(
                () -> open(request),
                lines -> Flux.fromStream(lines)
                        .filter(l -> l.startsWith("data:"))
                        .map(l -> l.substring(5).trim())
                        .takeWhile(data -> !"[DONE]".equals(data))
                        .map(data -> toChunk(data, request, streamId)),
                Stream::close)
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(this::mapError);
    }

    /** Opens the event stream; a non-2xx answer is read in full and raised as the error of the call. */
    private Stream<String> open(LlmChatRequest request) {
        try {
            String body = OpenAiWireMapper.JSON.writeValueAsString(request.getWireBody() != null
                    ? OpenAiWireMapper.rawChatBody(request, true) : OpenAiWireMapper.chatBody(request, true));
            HttpResponse<Stream<String>> r = client.postLines("/chat/completions", body);
            if (r.statusCode() / 100 != 2) {
                String text;
                try (Stream<String> lines = r.body()) {
                    text = lines.collect(Collectors.joining("\n"));
                }
                throw OpenAiWireClient.httpError(id, r.statusCode(), r.headers().allValues("retry-after"), text);
            }
            return r.body();
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw ProviderErrorClassifier.classify(id, e);
        }
    }

    private LlmStreamChunk toChunk(String data, LlmChatRequest request, String streamId) {
        try {
            LlmStreamChunk c = OpenAiWireMapper.streamChunk(OpenAiWireMapper.JSON.readValue(data, Map.class), id,
                    request.getModel(), streamId);
            if (request.getWireBody() != null) {
                c.setWireData(data);
            }
            return c;
        } catch (Exception e) {
            throw new LlmProviderException(id, "unreadable stream event: " + data, e);
        }
    }

    private LlmException mapError(Throwable t) {
        return t instanceof LlmException le ? le : ProviderErrorClassifier.classify(id, t);
    }

    @Override
    public LlmEmbeddingResponse embed(LlmEmbeddingRequest request) {
        try {
            boolean raw = request.getWireBody() != null;
            String body = OpenAiWireMapper.JSON.writeValueAsString(raw ? OpenAiWireMapper.rawEmbeddingBody(request)
                    : OpenAiWireMapper.embeddingBody(request));
            HttpResponse<String> r = client.post("/embeddings", body);
            if (r.statusCode() / 100 != 2) {
                throw OpenAiWireClient.httpError(id, r.statusCode(), r.headers().allValues("retry-after"), r.body());
            }
            Map<String, Object> json = OpenAiWireMapper.JSON.readValue(r.body(), Map.class);
            var out = OpenAiWireMapper.embeddingResponse(json, id, request.getModel());
            if (raw) {
                out.setWireBody(json);
            }
            return out;
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw ProviderErrorClassifier.classify(id, e);
        }
    }

    @Override
    public com.llmate.model.LlmImageResponse generateImage(com.llmate.model.LlmImageRequest request) {
        try {
            Map<String, Object> b = new java.util.LinkedHashMap<>();
            if (request.getWireBody() != null) {
                b.putAll(request.getWireBody());
                b.remove("x_llmate");
            } else {
                b.put("prompt", request.getPrompt());
                putIfSet(b, "n", request.getN());
                putIfSet(b, "size", request.getSize());
                putIfSet(b, "quality", request.getQuality());
                putIfSet(b, "style", request.getStyle());
                if (request.getOptions() != null) {
                    request.getOptions().forEach((k, v) -> putIfSet(b, k, v));
                }
            }
            b.put("model", request.getModel());
            HttpResponse<String> r = client.post("/images/generations", OpenAiWireMapper.JSON.writeValueAsString(b));
            if (r.statusCode() / 100 != 2) {
                throw OpenAiWireClient.httpError(id, r.statusCode(), r.headers().allValues("retry-after"), r.body());
            }
            Map<String, Object> json = OpenAiWireMapper.JSON.readValue(r.body(), Map.class);
            java.util.List<com.llmate.model.LlmImageResponse.GeneratedImage> images = new java.util.ArrayList<>();
            if (json.get("data") instanceof java.util.List<?> data) {
                for (Object o : data) {
                    if (o instanceof Map<?, ?> m) {
                        images.add(new com.llmate.model.LlmImageResponse.GeneratedImage((String) m.get("url"),
                                (String) m.get("b64_json"), (String) m.get("revised_prompt")));
                    }
                }
            }
            java.time.Instant created = json.get("created") instanceof Number n ? java.time.Instant.ofEpochSecond(n.longValue()) : null;
            var out = new com.llmate.model.LlmImageResponse(id, request.getModel(), images, created);
            if (request.getWireBody() != null) {
                out.setWireBody(json);
            }
            return out;
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw ProviderErrorClassifier.classify(id, e);
        }
    }

    private static void putIfSet(Map<String, Object> b, String k, Object v) {
        if (v != null) {
            b.put(k, v);
        }
    }

    @Override
    public com.llmate.model.LlmPassthroughResponse passthrough(com.llmate.model.LlmPassthroughRequest request) {
        try {
            if (request.stream()) {
                HttpResponse<java.io.InputStream> sr = client.sendStream(request.method(), request.path(), request.query(),
                        request.contentType(), request.body());
                if (sr.statusCode() / 100 != 2) {
                    try (var in = sr.body()) {
                        throw OpenAiWireClient.httpError(id, sr.statusCode(), sr.headers().allValues("retry-after"),
                                new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
                return new com.llmate.model.LlmPassthroughResponse(sr.statusCode(),
                        sr.headers().firstValue("content-type").orElse(null), null, sr.body());
            }
            HttpResponse<byte[]> r = client.send(request.method(), request.path(), request.query(), request.contentType(),
                    request.body());
            if (r.statusCode() / 100 != 2) {
                throw OpenAiWireClient.httpError(id, r.statusCode(), r.headers().allValues("retry-after"),
                        new String(r.body(), java.nio.charset.StandardCharsets.UTF_8));
            }
            return new com.llmate.model.LlmPassthroughResponse(r.statusCode(),
                    r.headers().firstValue("content-type").orElse(null), r.body());
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw ProviderErrorClassifier.classify(id, e);
        }
    }

    /** Factory for provider type {@code azure-openai-passthrough}: the same wire adapter on an Azure OpenAI resource. */
    @Component
    public static class AzureFactory implements ProviderClientFactory {
        @Override
        public String providerType() {
            return "azure-openai-passthrough";
        }

        @Override
        public LlmProviderAdapter create(Deployment deployment) {
            return new OpenAiWireAdapter(deployment, null, true);
        }

        @Override
        public LlmProviderAdapter create(Deployment deployment, Duration httpTimeout) {
            return new OpenAiWireAdapter(deployment, httpTimeout, true);
        }
    }

    /** Factory for provider type {@code openai-passthrough}. */
    @Component
    public static class Factory implements ProviderClientFactory {
        @Override
        public String providerType() {
            return "openai-passthrough";
        }

        @Override
        public LlmProviderAdapter create(Deployment deployment) {
            return new OpenAiWireAdapter(deployment, null);
        }

        @Override
        public LlmProviderAdapter create(Deployment deployment, Duration httpTimeout) {
            return new OpenAiWireAdapter(deployment, httpTimeout);
        }
    }
}
