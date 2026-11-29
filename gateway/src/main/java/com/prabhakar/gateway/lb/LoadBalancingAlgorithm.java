package com.prabhakar.gateway.lb;

/** Names of the available algorithms. Used in config and in the admin API. */
public enum LoadBalancingAlgorithm {
    ROUND_ROBIN,
    WEIGHTED_ROUND_ROBIN,
    LEAST_CONNECTIONS,
    CONSISTENT_HASH
}
