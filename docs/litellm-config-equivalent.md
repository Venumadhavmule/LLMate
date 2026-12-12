# LiteLLM `config.yaml` → LLMate `application.yml`

LiteLLM's proxy reads one YAML file with `model_list`, `router_settings` and `litellm_settings`. LLMate reads the same
ideas from Spring configuration under the `llmate:` prefix. This page gives the equivalent of each LiteLLM key and
one worked example. Keys are kebab-case in YAML and map to the camelCase getters of `LlmateProperties`.

## Worked example

LiteLLM:

```yaml
model_list:
  - model_name: gpt-4o
    litellm_params:
      model: openai/gpt-4o
      api_key: os.environ/OPENAI_API_KEY
      rpm: 500
      tpm: 300000
      order: 1
    model_info:
      id: openai-gpt4o-eu
  - model_name: gpt-4o
    litellm_params:
      model: azure/gpt-4o-deployment
      api_base: https://my-azure.openai.azure.com
      api_key: os.environ/AZURE_API_KEY
      order: 2
      timeout: 30
  - model_name: claude
    litellm_params:
      model: anthropic/claude-3-5-sonnet-20241022
      api_key: os.environ/ANTHROPIC_API_KEY
      max_parallel_requests: 8

router_settings:
  routing_strategy: least-busy
  num_retries: 2
  allowed_fails: 3
  cooldown_time: 30
  timeout: 60
  fallbacks:
    - gpt-4o: [claude]

litellm_settings:
  drop_params: true
```

LLMate (`application.yml`, or the same keys in `application.properties`):

```yaml
llmate:
  model-list:
    - name: gpt-4o
      id: openai-gpt4o-eu
      provider: openai
      model: gpt-4o
      api-key: ${OPENAI_API_KEY}
      rpm: 500
      tpm: 300000
      order: 1
    - name: gpt-4o
      provider: azure
      model: gpt-4o-deployment
      base-url: https://my-azure.openai.azure.com
      api-key: ${AZURE_API_KEY}
      order: 2
      timeout: 30s
    - name: claude
      provider: anthropic
      model: claude-3-5-sonnet-20241022
      api-key: ${ANTHROPIC_API_KEY}
      max-parallel-requests: 8
  routing:
    strategy: least-busy
    retry:
      num-retries: 2
    cooldown:
      enabled: true
      allowed-fails: 3
      time: 30s
    timeout: 60s
    drop-params: true
    fallbacks:
      - claude
```

Notes on the example:

- `model_name` is the group name, so it is `name` in LLMate. A deployment's own id is `model_info.id` → `id`.
- LiteLLM's `provider/model` string in `litellm_params.model` is split: the prefix is `provider`, the rest is `model`.
  The `azure/…` and `anthropic/…` prefixes map to the `azure` and `anthropic` providers.
- Durations: LiteLLM uses seconds as numbers; LLMate takes Spring durations (`30s`, `5m`) or plain seconds.
- `cooldown.enabled` is off by default in LLMate. Set it to `true` to mirror LiteLLM's cooldowns.

## Key mapping

### `model_list[n]`

| LiteLLM | LLMate (`llmate.model-list[n].…`) | Notes |
|---|---|---|
| `model_name` | `name` | Group name the caller asks for. |
| `model_info.id` | `id` | Deployment id. |
| `litellm_params.model` (`provider/model`) | `provider` + `model` | Split at the first `/`. Without a prefix LLMate defaults the provider to `openai-compatible`. |
| `litellm_params.api_key` | `api-key` | Use `${ENV_VAR}`, not `os.environ/…`. Shared secrets: `credential-name` with `llmate.credentials.<name>`. |
| `litellm_params.api_base` | `base-url` | |
| `litellm_params.api_version` | `api-version` | Azure. |
| `litellm_params.organization` | `organization` | |
| `litellm_params.azure_ad_token` / `azure_ad_token_provider` | `azure-ad-token` / `azure-ad` | |
| `litellm_params.rpm` / `tpm` | `rpm` / `tpm` | Per deployment, 0 = unlimited. |
| `itpm`, `otpm`, `rpd`, `tpd` | `itpm`, `otpm`, `rpd`, `tpd` | |
| `litellm_params.order` | `order` | Lower tiers are tried first. |
| `litellm_params.weight` | `weight` | Pick weight. |
| `litellm_params.max_parallel_requests` | `max-parallel-requests` | Soft cap on in-flight calls. |
| `litellm_params.timeout` / `stream_timeout` | `timeout` / `stream-timeout` | |
| `litellm_params.cooldown_time` | `cooldown-time` | |
| `litellm_params.max_budget` / `budget_duration` | `max-budget` / `budget-duration` | |
| `litellm_params.tags` | `tags` | Tag routing. |
| `litellm_params.input_cost_per_token`, `output_cost_per_token` | `cost-per-million-tokens` | Optional override; otherwise the model catalogue (generated from LiteLLM's price file) prices the call. |

### `router_settings`

| LiteLLM | LLMate | Notes |
|---|---|---|
| `routing_strategy` | `llmate.routing.strategy` | `simple-shuffle` (default), `least-busy`, `lowest-latency`, `lowest-cost`, `lowest-usage`, `custom:<bean>`. |
| `num_retries` | `llmate.routing.retry.num-retries` | |
| `allowed_fails` | `llmate.routing.cooldown.allowed-fails` | |
| `allowed_fails_policy` | `llmate.routing.cooldown.per-error-allowed-fails.<kind>` | |
| `cooldown_time` | `llmate.routing.cooldown.time` | |
| `timeout` | `llmate.routing.timeout` | Request and deployment values win. |
| `stream_timeout` | `llmate.routing.stream-timeout` | |
| `fallbacks` | `llmate.routing.fallbacks` | See the difference below. |
| `context_window_fallbacks` | `llmate.routing.context-window-fallbacks.<group>` | |
| `default_fallbacks` | `llmate.routing.fallbacks` (the `*` entry) | |
| `model_group_alias` | `llmate.routing.aliases.<name>=<provider/model>` | |
| `routing_groups` | `llmate.routing.routing-groups` | |
| `default_model` / `default_deployment` | `llmate.routing.default-provider`, `llmate.routing.default-model` | Built-in default. See the note on strict resolution below. |

### `litellm_settings`

| LiteLLM | LLMate | Notes |
|---|---|---|
| `drop_params` | `llmate.routing.drop-params` | |
| `cache`, `cache_params` | `llmate.cache.*` | Exact-match only; semantic cache is open (TODO 9.3). |
| `callbacks`, `success_callback`, `failure_callback` | not supported | Observability goes through Micrometer (`llmate.router.*`). |

## Known differences

- **Fallbacks have a different shape.** LiteLLM's `fallbacks` is a list of `{group: [targets]}` maps. LLMate's
  `llmate.routing.fallbacks` is one ordered list (the `*` chain) tried when a request's group has no usable deployment, and
  `llmate.routing.context-window-fallbacks.<group>` is the per-group context-window chain. A per-group chain of ordinary
  fallbacks is not yet a separate key.
- **Lists in properties.** In `application.properties` the list form is `llmate.model-list[0].name=…`,
  `llmate.model-list[1].name=…`. The YAML form above is clearer.
- **Name resolution.** LiteLLM resolves an unknown name through wildcards, `default_deployment` and default fallbacks.
  LLMate resolves it through the group, the alias, a `provider/model` shorthand, the `*` chain and the built-in default
  (decision D1 in `_arnaud/TODO-parity-LiteLLM.md`).
- **Not supported:** `general_settings`, virtual keys, the proxy's database and UI, pass-through routes, guardrails.

## Converter

No converter script is provided. The mapping above is small enough to do by hand, and the example in this file is a
complete starting point. A script (`tools/litellm-config-to-llmate.py`) can be added on demand.
