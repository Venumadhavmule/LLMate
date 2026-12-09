#!/usr/bin/env python3
"""Builds src/main/resources/llmate/model-catalog.json from LiteLLM's model_prices_and_context_window.json.

Usage: gen-model-catalog.py <litellm json> <output json>
Keeps chat / embedding models of the providers LLMate has adapters for, keyed "<llmate provider>/<model>".
Tier (prompt tokens above tierTokens): inCostAbove, outCostAbove, cacheReadCostAbove, cacheWriteCostAbove.
Fields: in (max input tokens), inCost / outCost / cacheReadCost / cacheWriteCost (USD per million tokens), mode, vision, tools, json, audioInput, videoInput, reasoning (the last three only when stated), imageCost (per image), charCost (per million characters), secondCost (per second), audioInCost (audio-transcription models: audio input token, per million); image / speech / transcription models keep their LiteLLM mode.
"""
import json, sys

PROVIDERS = {
    "openai": "openai", "anthropic": "anthropic", "mistral": "mistral", "gemini": "googlegenai",
    "groq": "groq", "deepseek": "deepseek", "perplexity": "perplexity", "cohere": "cohere", "cohere_chat": "cohere",
    "nvidia_nim": "nvidia", "moonshot": "moonshot", "minimax": "minimax",
}
MODES = {"chat", "embedding", "completion", "responses"}
# priced per unit, not per chat token: image_generation (imageCost), audio_speech (charCost), audio_transcription (secondCost)
UNIT_MODES = {"image_generation", "audio_speech", "audio_transcription"}

src = json.load(open(sys.argv[1]))
out = {}
for key, v in src.items():
    if not isinstance(v, dict) or key == "sample_spec":
        continue
    prov = PROVIDERS.get(v.get("litellm_provider"))
    if not prov or v.get("mode") not in MODES | UNIT_MODES:
        continue
    model = key.split("/", 1)[1] if key.startswith(v["litellm_provider"] + "/") else key
    if "/" in model:
        continue
    e = {}
    if isinstance(v.get("max_input_tokens"), int):
        e["in"] = v["max_input_tokens"]
    elif isinstance(v.get("max_tokens"), int):
        e["in"] = v["max_tokens"]
    for src_k, dst in (("input_cost_per_token", "inCost"), ("output_cost_per_token", "outCost"),
                       ("cache_read_input_token_cost", "cacheReadCost"),
                       ("cache_creation_input_token_cost", "cacheWriteCost")):
        if isinstance(v.get(src_k), (int, float)):
            e[dst] = round(v[src_k] * 1e6, 6)
    # one tier: the lowest "<field>_above_<N>k_tokens" threshold (plain variants only, no _batches/_flex/...)
    import re
    tiers = sorted({int(m.group(1)) for k2 in v for m in [re.fullmatch(r"input_cost_per_token_above_(\d+)k_tokens", k2)] if m})
    if tiers:
        n = tiers[0]
        e["tierTokens"] = n * 1000
        for src_k, dst in (("input_cost_per_token", "inCostAbove"), ("output_cost_per_token", "outCostAbove"),
                           ("cache_read_input_token_cost", "cacheReadCostAbove"),
                           ("cache_creation_input_token_cost", "cacheWriteCostAbove")):
            x = v.get("%s_above_%dk_tokens" % (src_k, n))
            if isinstance(x, (int, float)):
                e[dst] = round(x * 1e6, 6)
    e["mode"] = v["mode"] if v["mode"] in UNIT_MODES else "embedding" if v["mode"] == "embedding" else "chat"
    for src_k, dst, scale in (("output_cost_per_image", "imageCost", 1), ("input_cost_per_character", "charCost", 1e6),
                              ("input_cost_per_second", "secondCost", 1)):
        if isinstance(v.get(src_k), (int, float)):
            e[dst] = round(v[src_k] * scale, 6)
    # token-priced transcription (gpt-4o-transcribe): the audio input token price, USD per million tokens
    if v["mode"] == "audio_transcription" and isinstance(v.get("input_cost_per_audio_token"), (int, float)):
        e["audioInCost"] = round(v["input_cost_per_audio_token"] * 1e6, 6)
    if v.get("supports_vision"):
        e["vision"] = True
    if v.get("supports_function_calling"):
        e["tools"] = True
    if v.get("supports_response_schema"):
        e["json"] = True
    # tri-state flags: written only when LiteLLM states them (absent = unknown = allowed)
    if isinstance(v.get("supports_audio_input"), bool):
        e["audioInput"] = v["supports_audio_input"]
    if isinstance(v.get("supports_video_input"), bool):
        e["videoInput"] = v["supports_video_input"]
    if isinstance(v.get("supports_assistant_prefill"), bool):
        e["assistantPrefill"] = v["supports_assistant_prefill"]
    if isinstance(v.get("supports_reasoning"), bool):
        e["reasoning"] = v["supports_reasoning"]
    out[prov + "/" + model] = e
json.dump(dict(sorted(out.items())), open(sys.argv[2], "w"), separators=(",", ":"), ensure_ascii=False)
print(len(out), "models")
