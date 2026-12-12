package com.llmate.exception;

/** Raised when the provider or deployment budget of a target is used up (HTTP 429, error code {@code BudgetExceeded}). */
public class LlmBudgetExceededException extends LlmException {

    public LlmBudgetExceededException(String message) {
        super(LlmErrorCode.LLM_BUDGET_EXCEEDED, message);
    }

    @Override
    public int upstreamStatus() {
        return 429;
    }
}
