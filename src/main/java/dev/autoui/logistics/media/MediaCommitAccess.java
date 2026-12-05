package dev.autoui.logistics.media;

/** Access and admission for the selected ports; a write veto never calls the provider. */
public interface MediaCommitAccess {
    MediaCommitAccess UNGUARDED = new MediaCommitAccess() {
        @Override public boolean portCurrent(boolean source) { return true; }
        @Override public void attemptedWrite(boolean source) {}
    };

    boolean portCurrent(boolean source);
    void attemptedWrite(boolean source);

    default boolean budgeted() { return false; }
    default void beginProbeSequence() {}
    default void endProbeSequence() {}
    default boolean reserve(int writes, int settlementProbes) { return true; }
    default void settle() {}

    /** Only reversible work may yield. No provider failure or missing port is implied. */
    final class Deferred extends RuntimeException {
        public static final Deferred BUDGET = new Deferred();
        public static final Deferred COOLDOWN = new Deferred();
        public static final Deferred NO_POWER = new Deferred();
        public static final Deferred CANCELLED = new Deferred();

        private Deferred() { super(null, null, false, false); }
    }

    default boolean beforeExtract() { return current(false) && beforeWrite(true); }
    default boolean beforeWrite(boolean source) { return check(source, true); }
    default boolean current(boolean source) { return check(source, false); }

    private boolean check(boolean source, boolean writing) {
        try {
            if (!portCurrent(source)) return false;
            if (writing) attemptedWrite(source);
            return true;
        } catch (Deferred deferred) {
            throw deferred;
        } catch (RuntimeException unavailablePort) {
            return false;
        }
    }
}
