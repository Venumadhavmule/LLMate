package com.llmate.routing;

import java.util.List;
import java.util.Optional;

/**
 * Custom selection strategy (LiteLLM {@code CustomRoutingStrategyBase}): a Spring bean named in
 * {@code llmate.routing.strategy=custom:<beanName>} (or a {@code group-strategy} entry) chooses the deployment among
 * the candidates left by the built-in filters, the {@link CandidateFilter} beans and the {@code order} tier. An empty
 * answer fails the pick ({@code LlmNoProviderFoundException}).
 */
@FunctionalInterface
public interface DeploymentSelector {
    Optional<Deployment> select(String group, List<Deployment> candidates);
}
