#!/usr/bin/env python3
"""Builds src/main/resources/llmate/model-catalog.json from LiteLLM's model_prices_and_context_window.json.

Usage: gen-model-catalog.py <litellm json> <output json>
Keeps chat / embedding models of the providers LLMate has adapters for, keyed "<llmate provider>/<model>".
Fields: in (max input tokens), inCost / outCost (USD per million tokens), mode, vision, tools, json.
"""
import json, sys

PROVIDERS = {
    "openai": "openai", "anthropic": "anthropic", "mistral": "mistral", "gemini": "googlegenai",
    "groq": "groq", "deepseek": "deepseek", "perplexity": "perplexity", "cohere": "cohere", "cohere_chat": "cohere",
    "nvidia_nim": "nvidia", "moonshot": "moonshot", "minimax": "minimax",
}
MODES = {"chat", "embedding", "completion", "responses"}

src = json.load(open(sys.argv[1]))
out = {}
for key, v in src.items():
    if not isinstance(v, dict) or key == "sample_spec":
        continue
    prov = PROVIDERS.get(v.get("litellm_provider"))
    if not prov or v.get("mode") not in MODES:
        continue
    model = key.split("/", 1)[1] if key.startswith(v["litellm_provider"] + "/") else key
    if "/" in model:
        continue
    e = {}
    if isinstance(v.get("max_input_tokens"), int):
        e["in"] = v["max_input_tokens"]
    elif isinstance(v.get("max_tokens"), int):
        e["in"] = v["max_tokens"]
    for src_k, dst in (("input_cost_per_token", "inCost"), ("output_cost_per_token", "outCost")):
        if isinstance(v.get(src_k), (int, float)):
            e[dst] = round(v[src_k] * 1e6, 6)
    e["mode"] = "embedding" if v["mode"] == "embedding" else "chat"
    if v.get("supports_vision"):
        e["vision"] = True
    if v.get("supports_function_calling"):
        e["tools"] = True
    if v.get("supports_response_schema"):
        e["json"] = True
    out[prov + "/" + model] = e
json.dump(dict(sorted(out.items())), open(sys.argv[2], "w"), separators=(",", ":"), ensure_ascii=False)
print(len(out), "models")
