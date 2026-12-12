package com.llmate.routing;

import com.llmate.config.LlmateProperties;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;

/**
 * LAR-1 classification (LiteLLM {@code router_strategy/lar1_routing.py}): the agent confidence in
 * {@code providerOptions.lar1} picks a deployment type, which LLMate matches with the tag {@code lar1:<type>}.
 * Pure: the same inputs always give the same type.
 */
public final class Lar1 {

    /** Prefix of the routing tag a deployment carries for its LAR-1 type (LiteLLM {@code model_info.type}). */
    public static final String TAG_PREFIX = "lar1:";

    private Lar1() {
    }

    /** Fails the startup unless {@code 0 < low < medium < high < 1} (LiteLLM {@code _normalize_thresholds}). */
    public static void checkThresholds(LlmateProperties.RoutingConfig r) {
        double low = r.getLar1ConfidenceThresholdLow();
        double medium = r.getLar1ConfidenceThresholdMedium();
        double high = r.getLar1ConfidenceThresholdHigh();
        if (!(0 < low && low < medium && medium < high && high < 1)) {
            throw new IllegalStateException("LAR-1 thresholds must satisfy 0 < low < medium < high < 1, got low="
                    + low + ", medium=" + medium + ", high=" + high);
        }
    }

    /**
     * The target type for the {@code lar1} metadata (a map with {@code confidence}, {@code evidence}, {@code time}); a
     * missing or invalid value is the default metadata (confidence 0.5, no evidence, time NOW), as in LiteLLM.
     */
    public static String classify(Object metadata, LlmateProperties.RoutingConfig r) {
        double confidence = 0.5;
        boolean unverified = false;
        boolean mem = false;
        if (metadata instanceof Map<?, ?> m) {
            Double c = confidenceOf(m.get("confidence"));
            if (c != null) {
                confidence = c;
            } else if (m.get("confidence") != null) {
                return classifyDefault(r); // invalid metadata as a whole falls back to the defaults
            }
            if (m.get("evidence") instanceof Collection<?> ev) {
                for (Object e : ev) {
                    if (e != null && "UNVERIFIED".equals(e.toString().toUpperCase(Locale.ROOT))) {
                        unverified = true;
                    }
                }
            }
            mem = m.get("time") != null && "MEM".equals(m.get("time").toString().toUpperCase(Locale.ROOT));
        }
        if (unverified) {
            return "cloud-smart";
        }
        if (mem) {
            return "cloud-fast";
        }
        if (confidence < r.getLar1ConfidenceThresholdLow()) {
            return "cloud-smart";
        }
        if (confidence < r.getLar1ConfidenceThresholdMedium()) {
            return "cloud-fast";
        }
        if (confidence < r.getLar1ConfidenceThresholdHigh()) {
            return "local";
        }
        return "deep";
    }

    private static String classifyDefault(LlmateProperties.RoutingConfig r) {
        return classify(null, r);
    }

    private static Double confidenceOf(Object v) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return d >= 0.0 && d <= 1.0 ? d : null;
        }
        return null;
    }
}
