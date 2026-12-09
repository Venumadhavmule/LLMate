package com.llmate.exception;

public enum LlmErrorCode {
  LLM_BAD_REQUEST("BadRequest", 400),
  LLM_AUTH_FAILED("UpstreamAuthenticationFailed", 401),
  LLM_PROVIDER_NOT_FOUND("ProviderNotFound", 404),
  LLM_RATE_LIMIT("RateLimitExceeded", 429),
  LLM_BUDGET_EXCEEDED("BudgetExceeded", 429),
  LLM_PROVIDER_ERROR("UpstreamProviderError", 502),
  LLM_CONTEXT_WINDOW("ContextWindowExceeded", 400),
  LLM_CONTENT_POLICY("ContentPolicyViolation", 400),
  LLM_PERMISSION_DENIED("UpstreamPermissionDenied", 403),
  LLM_TIMEOUT("UpstreamTimeout", 504),
  LLM_UNAVAILABLE("UpstreamUnavailable", 503),
  LLM_NO_DEPLOYMENT("NoDeployment", 503),
  LLM_INTERNAL_ERROR("InternalError", 500);

  private final String code;
  private final int status;

  LlmErrorCode(String code, int status) {
    this.code = code;
    this.status = status;
  }

  public String getCode() {
    return code;
  }

  public int getStatus() {
    return status;
  }
}
