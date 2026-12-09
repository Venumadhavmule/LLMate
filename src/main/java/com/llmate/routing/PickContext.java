package com.llmate.routing;

import java.util.Set;

/**
 * What a pick knows about the call being routed: the model group, the request tags, the size of the request
 * (estimated prompt and expected output tokens, 0 when unknown) and the number of embedding inputs (0 = not a batch).
 * Built at pick time from the per-thread values the gateway sets ({@code withRequestSize}, {@code withBatchSize}).
 */
public record PickContext(String group, Set<String> tags, double promptTokens, double outputTokens, int batchSize) {

    public PickContext {
        tags = tags == null ? Set.of() : Set.copyOf(tags);
    }

    /** A context with only the group known (no request size, no batch). */
    public static PickContext of(String group) {
        return new PickContext(group, Set.of(), 0, 0, 0);
    }
}
