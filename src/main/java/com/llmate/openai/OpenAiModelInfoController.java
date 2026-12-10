package com.llmate.openai;

import com.llmate.gateway.LlmGateway;
import com.llmate.routing.Deployment;
import com.llmate.routing.DeploymentRegistry;
import com.llmate.routing.ModelCatalog;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * LiteLLM's {@code GET /v1/model/info} (proxy {@code model_info_v1}): one entry per deployment of the model list,
 * {@code {model_name, litellm_params, model_info}}, with the catalogue data (prices per token, context window,
 * capabilities) merged into {@code model_info} and no credential. {@code litellm_model_id} narrows it to one deployment
 * (unknown id: 400, as LiteLLM). Not ported: alias rows, wildcard expansion, team / access filters (no auth, D3).
 */
@RestController
@RequestMapping("/v1")
public class OpenAiModelInfoController {

    private final LlmGateway gateway;

    public OpenAiModelInfoController(LlmGateway gateway) {
        this.gateway = gateway;
    }

    @GetMapping("/model/info")
    public Map<String, Object> modelInfo(@RequestParam(value = "litellm_model_id", required = false) String id) {
        DeploymentRegistry reg = gateway.router().deployments();
        List<Map<String, Object>> data = new ArrayList<>();
        for (String group : new TreeSet<>(reg.groups())) {
            for (Deployment d : reg.deployments(group)) {
                if (id == null || id.equals(d.id())) {
                    data.add(entry(reg, d));
                }
            }
        }
        if (id != null && data.isEmpty()) {
            throw new OpenAiController.OpenAiBadRequest("Model id = " + id + " not found on llmate", "litellm_model_id", null);
        }
        return Map.of("data", data);
    }

    static Map<String, Object> entry(DeploymentRegistry reg, Deployment d) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("model", d.providerType() + "/" + d.model());
        putIf(params, "api_base", d.baseUrl());
        putIf(params, "api_version", d.options().get(Deployment.API_VERSION));
        putIf(params, "organization", d.options().get(Deployment.ORGANIZATION));
        if (d.rpm() > 0) {
            params.put("rpm", d.rpm());
        }
        if (d.tpm() > 0) {
            params.put("tpm", d.tpm());
        }
        if (d.maxParallelRequests() > 0) {
            params.put("max_parallel_requests", d.maxParallelRequests());
        }
        params.put("weight", d.weight());
        params.put("order", d.order());
        if (!d.tags().isEmpty()) {
            params.put("tags", new TreeSet<>(d.tags()));
        }

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("id", d.id());
        info.put("db_model", false);
        info.put("litellm_provider", d.providerType());
        ModelCatalog.Info c = reg.info(d).orElse(null);
        Integer maxIn = reg.maxInputTokensOf(d);
        Integer maxOut = reg.maxOutputTokensOf(d);
        info.put("max_input_tokens", maxIn);
        info.put("max_output_tokens", maxOut);
        info.put("max_tokens", maxOut != null ? maxOut : maxIn);
        double[] p = reg.price(d).orElse(null);
        info.put("input_cost_per_token", p == null ? null : perToken(p[0]));
        info.put("output_cost_per_token", p == null ? null : perToken(p[1]));
        if (p != null && p.length > 2) {
            putIf(info, "cache_read_input_token_cost", perToken(p[2]));
            putIf(info, "cache_creation_input_token_cost", perToken(p[3]));
        }
        if (c != null) {
            info.put("mode", c.mode());
            info.put("supports_vision", c.vision());
            info.put("supports_function_calling", c.tools());
            info.put("supports_response_schema", c.json());
            putIf(info, "supports_reasoning", c.reasoning());
            putIf(info, "supports_audio_input", c.audioInput());
            putIf(info, "supports_video_input", c.videoInput());
            putIf(info, "supports_assistant_prefill", c.assistantPrefill());
            putIf(info, "output_cost_per_image", c.imageCost());
            putIf(info, "input_cost_per_character", c.charCost() == null ? null : perToken(c.charCost()));
            putIf(info, "input_cost_per_second", c.secondCost());
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model_name", d.group());
        m.put("litellm_params", params);
        m.put("model_info", info);
        return m;
    }

    /** LLMate prices are per million tokens, LiteLLM's {@code *_cost_per_token} per token; NaN = unknown. */
    private static Double perToken(double perMillion) {
        return Double.isNaN(perMillion) ? null : perMillion / 1_000_000d;
    }

    private static void putIf(Map<String, Object> m, String k, Object v) {
        if (v != null && !(v instanceof String s && s.isBlank())) {
            m.put(k, v);
        }
    }
}
