package com.llmate.exception;

/**
 * A custom {@code CandidateFilter} left no deployment of the group (LiteLLM: a plugin that empties the pipeline is an
 * error, never a fall back to the unfiltered pool). HTTP 503 with code {@code LLM_NO_DEPLOYMENT}.
 */
public class LlmNoDeploymentException extends LlmException {

    public LlmNoDeploymentException(String group, String filter, int candidatesBefore) {
        super(LlmErrorCode.LLM_NO_DEPLOYMENT, String.format(
                "No deployment of group '%s' is left by the candidate filter '%s' (%d candidate(s) before it). "
                        + "A filter that leaves nothing is an error; the pool is not restored.",
                group != null ? group : "(none)", filter, candidatesBefore));
    }
}
