package dev.autoui.logistics;

import net.minecraft.core.BlockPos;

/** Viewer-scoped, nonpersistent evidence for one edge in a graph reply. */
public record EdgeDiagnostic(State state, long windowUnits, Cause cause) {
    public static final int WINDOW_TICKS = 100;

    // Null state means no conclusive recent attempt; -1 units means never observed.
    public enum State { FLOWING, STARVED, BACKPRESSURED, THRESHOLD_IDLE, GATED_OFF, FAULTED }

    public record Cause(State state, int edge, int node, Handoff handoff) {}

    /** A published gateway and the authorized world location of the root in its peer. */
    public record Handoff(int viaNode, String lineId, int peerNode, BlockPos pos) {
        public Handoff { if (pos != null) pos = pos.immutable(); }
    }
}
