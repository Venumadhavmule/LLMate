package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import com.llmate.exception.LlmException;
import com.llmate.filter.LlmRequestFilter;
import com.llmate.gateway.LlmGateway;
import com.llmate.memory.LlmChatMemoryService;
import com.llmate.model.*;
import com.llmate.provider.LlmProviderAdapter;
import com.llmate.provider.ProviderRegistry;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** Hand-made fakes (no Mockito) shared by the router tests. */
final class RouterTestSupport {

    private RouterTestSupport() {
    }

    /** Scripted adapter: each call pops the next behaviour; the last one repeats. */
    static final class FakeAdapter implements LlmProviderAdapter {
        final String id;
        final Deque<Supplier<LlmChatResponse>> script = new ArrayDeque<>();
        final Deque<Supplier<Flux<LlmStreamChunk>>> streamScript = new ArrayDeque<>();
        final List<LlmChatRequest> calls = new ArrayList<>();
        boolean available = true;

        FakeAdapter(String id) {
            this.id = id;
        }

        FakeAdapter then(Supplier<LlmChatResponse> s) {
            script.add(s);
            return this;
        }

        FakeAdapter thenOk(String text) {
            return then(() -> ok(id, text));
        }

        FakeAdapter thenFail(LlmException e) {
            return then(() -> {
                throw e;
            });
        }

        FakeAdapter thenStream(Supplier<Flux<LlmStreamChunk>> s) {
            streamScript.add(s);
            return this;
        }

        @Override
        public String providerId() {
            return id;
        }

        @Override
        public Set<LlmCapability> capabilities() {
            return Set.of(LlmCapability.CHAT);
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public LlmChatResponse chat(LlmChatRequest request) {
            calls.add(request);
            Supplier<LlmChatResponse> s = script.size() > 1 ? script.poll() : script.peek();
            if (s == null) {
                throw new IllegalStateException("no script for " + id);
            }
            return s.get();
        }

        @Override
        public Flux<LlmStreamChunk> chatStream(LlmChatRequest request) {
            calls.add(request);
            Supplier<Flux<LlmStreamChunk>> s = streamScript.size() > 1 ? streamScript.poll() : streamScript.peek();
            if (s == null) {
                throw new IllegalStateException("no stream script for " + id);
            }
            return s.get();
        }
    }

    static LlmChatResponse ok(String provider, String text) {
        return new LlmChatResponse("id", provider, "m",
                List.of(new LlmChoice(0, LlmMessage.assistant(text), "stop")), LlmUsage.of(1, 1), Instant.now());
    }

    static Flux<LlmStreamChunk> tokens(String provider, String... deltas) {
        List<LlmStreamChunk> l = new ArrayList<>();
        for (String d : deltas) {
            l.add(LlmStreamChunk.token("s", provider, "m", d));
        }
        l.add(LlmStreamChunk.done("s", provider, "m", LlmUsage.empty()));
        return Flux.fromIterable(l);
    }

    static LlmChatRequest request(String provider, String model) {
        return LlmChatRequest.builder().provider(provider).model(model).userMessage("hi").build();
    }

    /** Wiring of router + gateway over the fakes, with a recording sleeper. */
    static final class Rig {
        final LlmateProperties props = new LlmateProperties();
        final List<Duration> sleeps = new ArrayList<>();
        ProviderRegistry registry;
        LlmRouter router;
        LlmGateway gateway;

        Rig configure(java.util.function.Consumer<LlmateProperties> c) {
            c.accept(props);
            return this;
        }

        Rig build(FakeAdapter... adapters) {
            registry = new ProviderRegistry(List.of(adapters));
            router = new LlmRouter(registry, props);
            gateway = new LlmGateway(router, registry, List.<LlmRequestFilter>of(), new LlmChatMemoryService(),
                    props, new RetryPolicy(props), RoutingMetrics.none(),
                    sleeps::add, () -> 0.0);
            return this;
        }
    }
}
