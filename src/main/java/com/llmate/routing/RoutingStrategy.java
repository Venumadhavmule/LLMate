package com.llmate.routing;

import java.util.List;

/**
 * One selection strategy of a model group (LiteLLM {@code routing_strategy}). {@link #narrow} keeps the candidates the
 * strategy prefers; the weighted random pick then breaks the ties. Strategies read the live numbers only through
 * {@link Probes}, so each one is a pure function and can be table-tested with a fake.
 */
interface RoutingStrategy {

    List<DeploymentRegistry.Entry> narrow(Probes probes, List<DeploymentRegistry.Entry> pool);

    /** The per-deployment numbers a strategy may look at. */
    interface Probes {
        int inFlight(DeploymentRegistry.Entry e);

        /** Moving-average latency in ms, or -1 when there is no sample. */
        double latency(DeploymentRegistry.Entry e);

        double cost(DeploymentRegistry.Entry e);

        long tokensLastMinute(DeploymentRegistry.Entry e);

        int requestsLastMinute(DeploymentRegistry.Entry e);

        /** Fraction of the best latency that still counts as "as fast" ({@code latency-buffer}). */
        double latencyBuffer();
    }
}
