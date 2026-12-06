package dev.autoui.logistics.dag;

import java.util.EnumSet;
import java.util.Set;

/**
 * Capability limits for a graph host. The member limit controls enrollment, not existing graph topology.
 * {@code directRadius} is a legacy wire field for portable position deltas; it never grants world access.
 */
public record ExecutionProfile(int maxNodes, int maxEdges, int maxDepth, Set<MediaType> allowedMedia,
                               boolean allowFeedbackEdges, boolean allowCrossCanvasHandoff,
                               int maxEdgeAttempts, int maxItems, int maxFluid, int maxEnergy,
                               int intervalTicks, int controllerRadius, int directRadius,
                               int maxParallelMembersPerNode, int maxHandoffPeersPerBuffer,
                               int chemicalBudgetPerTurn, int maxBackoffMultiplier) {
    private static final int MAX_EDGE_ATTEMPTS = 8, BASE_ITEMS = 256, BASE_FLUID = 8_000, BASE_ENERGY = 32_768;
    private static final int BASE_CHEMICAL = 8_000, MAX_BACKOFF = 8;
    private static final int BASE_INTERVAL = 20, MAX_CONTROLLER_RADIUS = 64;
    public static final int MIN_INTERVAL_TICKS = 2, MAX_THROUGHPUT_MULTIPLIER = 16;
    public static final int BASIC_PARALLEL_MEMBERS_PER_NODE = 16, MAX_PARALLEL_MEMBERS_PER_NODE = 64;
    public static final int MAX_HANDOFF_PEERS_PER_BUFFER = 8;
    public static final int UNLIMITED = Integer.MAX_VALUE;
    public static final int BASIC_CONTROLLER_RADIUS = 16;
    public static final int MAX_PORTABLE_POSITION_DELTA = 128;

    public static final ExecutionProfile DEFAULT = new ExecutionProfile(UNLIMITED, UNLIMITED,
            UNLIMITED, EnumSet.allOf(MediaType.class), true, true, MAX_EDGE_ATTEMPTS, BASE_ITEMS,
            BASE_FLUID, BASE_ENERGY, BASE_INTERVAL, BASIC_CONTROLLER_RADIUS, MAX_PORTABLE_POSITION_DELTA,
            BASIC_PARALLEL_MEMBERS_PER_NODE, MAX_HANDOFF_PEERS_PER_BUFFER, BASE_CHEMICAL, MAX_BACKOFF);

    public static ExecutionProfile controller(int interval, int multiplier, int members, int radius) {
        limit(multiplier - 1, MAX_THROUGHPUT_MULTIPLIER - 1, "throughput multiplier");
        return new ExecutionProfile(UNLIMITED, UNLIMITED, UNLIMITED, DEFAULT.allowedMedia(), true, true,
                MAX_EDGE_ATTEMPTS, BASE_ITEMS * multiplier, BASE_FLUID * multiplier, BASE_ENERGY * multiplier,
                interval, radius, MAX_PORTABLE_POSITION_DELTA, members, MAX_HANDOFF_PEERS_PER_BUFFER,
                BASE_CHEMICAL * multiplier, MAX_BACKOFF);
    }

    public ExecutionProfile(int maxNodes, int maxEdges, int maxDepth, Set<MediaType> allowedMedia,
                            boolean allowFeedbackEdges, boolean allowCrossCanvasHandoff,
                            int maxEdgeAttempts, int maxItems, int maxFluid, int maxEnergy,
                            int intervalTicks, int controllerRadius, int directRadius,
                            int maxParallelMembersPerNode, int maxHandoffPeersPerBuffer) {
        this(maxNodes, maxEdges, maxDepth, allowedMedia, allowFeedbackEdges, allowCrossCanvasHandoff,
                maxEdgeAttempts, maxItems, maxFluid, maxEnergy, intervalTicks, controllerRadius, directRadius,
                maxParallelMembersPerNode, maxHandoffPeersPerBuffer, BASE_CHEMICAL, MAX_BACKOFF);
    }

    public ExecutionProfile(int maxNodes, int maxEdges, int maxDepth, Set<MediaType> allowedMedia,
                            boolean allowFeedbackEdges, boolean allowCrossCanvasHandoff,
                            int maxEdgeAttempts, int maxItems, int maxFluid, int maxEnergy,
                            int intervalTicks, int controllerRadius, int directRadius) {
        this(maxNodes, maxEdges, maxDepth, allowedMedia, allowFeedbackEdges, allowCrossCanvasHandoff,
                maxEdgeAttempts, maxItems, maxFluid, maxEnergy, intervalTicks, controllerRadius, directRadius,
                allowCrossCanvasHandoff ? BASIC_PARALLEL_MEMBERS_PER_NODE : 1,
                allowCrossCanvasHandoff ? MAX_HANDOFF_PEERS_PER_BUFFER : 0);
    }

    public ExecutionProfile {
        limit(maxNodes, UNLIMITED, "nodes");
        limit(maxEdges, UNLIMITED, "edges");
        limit(maxDepth, UNLIMITED, "depth");
        limit(maxEdgeAttempts, MAX_EDGE_ATTEMPTS, "edge attempts");
        limit(maxItems, BASE_ITEMS * MAX_THROUGHPUT_MULTIPLIER, "items");
        limit(maxFluid, BASE_FLUID * MAX_THROUGHPUT_MULTIPLIER, "fluid");
        limit(maxEnergy, BASE_ENERGY * MAX_THROUGHPUT_MULTIPLIER, "energy");
        limit(chemicalBudgetPerTurn, BASE_CHEMICAL * MAX_THROUGHPUT_MULTIPLIER, "chemical");
        limit(maxBackoffMultiplier - 1, MAX_BACKOFF - 1, "backoff multiplier");
        limit(controllerRadius, MAX_CONTROLLER_RADIUS, "controller radius");
        limit(directRadius, MAX_PORTABLE_POSITION_DELTA, "portable position delta");
        limit(maxParallelMembersPerNode - 1, MAX_PARALLEL_MEMBERS_PER_NODE - 1, "parallel members");
        limit(maxHandoffPeersPerBuffer, MAX_HANDOFF_PEERS_PER_BUFFER, "handoff peers");
        if (intervalTicks < MIN_INTERVAL_TICKS) throw new IllegalArgumentException("Execution interval is too short");
        try {
            allowedMedia = Set.copyOf(allowedMedia);
        } catch (NullPointerException invalid) {
            throw new IllegalArgumentException("Missing allowed media", invalid);
        }
    }

    public int maxPortsPerNode() { return DagGraph.MAX_PORTS_PER_NODE; }

    private static void limit(int value, int max, String name) {
        if (value < 0 || value > max) throw new IllegalArgumentException("Invalid execution limit for " + name);
    }
}
