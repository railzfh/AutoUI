package dev.autoui.logistics.dag;

import java.util.List;

/** Extra member IDs in dispatch order; member zero is always the primary device. */
public record NodePolicy(boolean handoff, ParallelDispatchMode mode, List<Integer> members) {
    public static final int MAX_MEMBER_ID = ExecutionProfile.MAX_PARALLEL_MEMBERS_PER_NODE - 1;
    public static final NodePolicy DEFAULT = new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, List.of());

    public NodePolicy {
        if (mode == null || members == null || members.size() > MAX_MEMBER_ID) {
            throw new IllegalArgumentException("Invalid node policy");
        }
        long seen = 0;
        for (var member : members) {
            if (member == null || member <= 0 || member > MAX_MEMBER_ID || (seen & (1L << member)) != 0) {
                throw new IllegalArgumentException("Invalid or duplicate parallel member ID");
            }
            seen |= 1L << member;
        }
        members = List.copyOf(members);
    }
}
