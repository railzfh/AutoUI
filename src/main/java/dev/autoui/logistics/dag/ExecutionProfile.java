package dev.autoui.logistics.dag;

import java.util.EnumSet;
import java.util.Set;

/**
 * Capability limits for a graph host. A slower interval and zero budgets both further restrict execution.
 * {@code directRadius} is a legacy wire field for portable position deltas; it never grants world access.
 */
public record ExecutionProfile(int maxNodes, int maxEdges, int maxDepth, Set<MediaType> allowedMedia,
                               boolean allowFeedbackEdges, boolean allowCrossCanvasHandoff,
                               int maxEdgeAttempts, int maxItems, int maxFluid, int maxEnergy,
                               int intervalTicks, int controllerRadius, int directRadius,
                               int maxParallelMembersPerNode, int maxHandoffPeersPerBuffer,
                               int chemicalBudgetPerTurn, int maxBackoffMultiplier) {
    private static final int MAX_EDGE_ATTEMPTS = 8, MAX_ITEMS = 256, MAX_FLUID = 8_000, MAX_ENERGY = 32_768;
    private static final int MAX_CHEMICAL = 8_000, MAX_BACKOFF = 8;
    private static final int MIN_INTERVAL = 20, MAX_CONTROLLER_RADIUS = 64;
    public static final int BASIC_PARALLEL_MEMBERS_PER_NODE = 16, MAX_PARALLEL_MEMBERS_PER_NODE = 64;
    public static final int MAX_HANDOFF_PEERS_PER_BUFFER = 8;
    public static final int UNLIMITED = Integer.MAX_VALUE;
    public static final int BASIC_CONTROLLER_RADIUS = 16;
    public static final int MAX_PORTABLE_POSITION_DELTA = 128;

    public static final ExecutionProfile DEFAULT = new ExecutionProfile(UNLIMITED, UNLIMITED,
            UNLIMITED, EnumSet.allOf(MediaType.class), true, true, MAX_EDGE_ATTEMPTS, MAX_ITEMS,
            MAX_FLUID, MAX_ENERGY, MIN_INTERVAL, BASIC_CONTROLLER_RADIUS, MAX_PORTABLE_POSITION_DELTA,
            BASIC_PARALLEL_MEMBERS_PER_NODE, MAX_HANDOFF_PEERS_PER_BUFFER, MAX_CHEMICAL, MAX_BACKOFF);

    public ExecutionProfile(int maxNodes, int maxEdges, int maxDepth, Set<MediaType> allowedMedia,
                            boolean allowFeedbackEdges, boolean allowCrossCanvasHandoff,
                            int maxEdgeAttempts, int maxItems, int maxFluid, int maxEnergy,
                            int intervalTicks, int controllerRadius, int directRadius,
                            int maxParallelMembersPerNode, int maxHandoffPeersPerBuffer) {
        this(maxNodes, maxEdges, maxDepth, allowedMedia, allowFeedbackEdges, allowCrossCanvasHandoff,
                maxEdgeAttempts, maxItems, maxFluid, maxEnergy, intervalTicks, controllerRadius, directRadius,
                maxParallelMembersPerNode, maxHandoffPeersPerBuffer, MAX_CHEMICAL, MAX_BACKOFF);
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
        limit(maxItems, MAX_ITEMS, "items");
        limit(maxFluid, MAX_FLUID, "fluid");
        limit(maxEnergy, MAX_ENERGY, "energy");
        limit(chemicalBudgetPerTurn, MAX_CHEMICAL, "chemical");
        limit(maxBackoffMultiplier - 1, MAX_BACKOFF - 1, "backoff multiplier");
        limit(controllerRadius, MAX_CONTROLLER_RADIUS, "controller radius");
        limit(directRadius, MAX_PORTABLE_POSITION_DELTA, "portable position delta");
        limit(maxParallelMembersPerNode - 1, MAX_PARALLEL_MEMBERS_PER_NODE - 1, "parallel members");
        limit(maxHandoffPeersPerBuffer, MAX_HANDOFF_PEERS_PER_BUFFER, "handoff peers");
        if (intervalTicks < MIN_INTERVAL) throw new IllegalArgumentException("Execution interval is too short");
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
