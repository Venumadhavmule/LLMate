package com.llmate.provider;

import com.llmate.model.LlmUsage;
import org.springframework.ai.chat.metadata.Usage;

import java.lang.reflect.Method;
import java.util.Optional;

/**
 * Prompt-cache token counts, read from the provider's native usage object (Spring AI keeps it opaque): OpenAI style
 * {@code promptTokensDetails().cachedTokens()} (already inside the prompt count) and Anthropic style
 * {@code cacheReadInputTokens()} / {@code cacheCreationInputTokens()} (reported next to the prompt count, so they
 * are added to it). Tolerant: a native object without these accessors leaves the usage unchanged.
 */
public final class UsageDetails {

    private UsageDetails() {
    }

    public static LlmUsage apply(LlmUsage base, Usage u) {
        return base == null || u == null ? base : apply(base, u.getNativeUsage());
    }

    public static LlmUsage apply(LlmUsage base, Object nativeUsage) {
        if (base == null || nativeUsage == null) {
            return base;
        }
        long read = 0;
        long write = 0;
        boolean separate = false;
        Long r = number(nativeUsage, "cacheReadInputTokens");
        Long w = number(nativeUsage, "cacheCreationInputTokens");
        if (r != null || w != null) {
            separate = true;
            read = r == null ? 0 : r;
            write = w == null ? 0 : w;
        } else {
            Object details = call(nativeUsage, "promptTokensDetails");
            Long cached = details == null ? null : number(details, "cachedTokens");
            read = cached == null ? 0 : cached;
        }
        Object cd = call(nativeUsage, "completionTokensDetails");
        Long rt = cd == null ? null : number(cd, "reasoningTokens");
        int reasoning = rt == null ? 0 : (int) (long) rt;
        Double cost = reportedCost(nativeUsage);
        if (read <= 0 && write <= 0 && reasoning <= 0 && cost == null) {
            return base;
        }
        int prompt = base.getPromptTokens() + (separate ? (int) (read + write) : 0);
        LlmUsage out = new LlmUsage(prompt, base.getCompletionTokens(), prompt + base.getCompletionTokens(),
                (int) read, (int) write, reasoning, cost);
        return out;
    }

    /**
     * The cost the provider reported ({@code usage.cost}, OpenRouter style): a {@code cost()} accessor, or the
     * {@code cost} entry of the SDK's additional properties (the OpenAI Java SDK keeps unknown fields there).
     */
    static Double reportedCost(Object nativeUsage) {
        Object v = call(nativeUsage, "cost");
        if (v == null && call(nativeUsage, "_additionalProperties") instanceof java.util.Map<?, ?> m) {
            v = m.get("cost");
            Object num = v == null ? null : call(v, "asNumber");
            v = num != null ? num : v;
        }
        return v instanceof Number n && n.doubleValue() >= 0 ? n.doubleValue() : null;
    }

    private static Long number(Object o, String method) {
        Object v = call(o, method);
        return v instanceof Number n ? n.longValue() : null;
    }

    /** Value of a no-arg accessor, unwrapping {@link Optional}; null when absent or failing. */
    private static Object call(Object o, String method) {
        try {
            Method m = o.getClass().getMethod(method);
            m.setAccessible(true);
            Object v = m.invoke(o);
            return v instanceof Optional<?> opt ? opt.orElse(null) : v;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
