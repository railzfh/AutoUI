package dev.autoui.logistics;

import net.minecraft.core.BlockPos;

/** Viewer-scoped, nonpersistent evidence for one edge in a graph reply. */
public record EdgeDiagnostic(State state, long windowUnits, Cause cause, int backoffMultiplier) {
    public static final int WINDOW_TICKS = 100;

    public EdgeDiagnostic(State state, long windowUnits, Cause cause) {
        this(state, windowUnits, cause, 1);
    }

    // Null state means no conclusive recent attempt; -1 units means never observed.
    public enum State { FLOWING, STARVED, BACKPRESSURED, THRESHOLD_IDLE, GATED_OFF, FAULTED, OUT_OF_RANGE }

    /** Member zero is the main binding; -1 means no currently authorized, known world location. */
    public record Cause(State state, int edge, int node, Handoff handoff, int member) {
        public Cause(State state, int edge, int node, Handoff handoff) {
            this(state, edge, node, handoff, 0);
        }
    }

    /** A published gateway and the authorized world location of the root in its peer. */
    public record Handoff(int viaNode, String lineId, int peerNode, BlockPos pos) {
        public Handoff { if (pos != null) pos = pos.immutable(); }
    }
}
