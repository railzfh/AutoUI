package dev.autoui.logistics;

import dev.autoui.logistics.WorkBudgetGovernor.Work;

/** One owner gets at most one slice per server tick, in addition to the server-wide lane limits. */
final class BlueprintScanBudget {
    private final Work work;
    private int probes, maintenance;

    BlueprintScanBudget(Work work) {
        this.work = work;
        probes = work == Work.UNLIMITED ? Integer.MAX_VALUE : 192;
        maintenance = work == Work.UNLIMITED ? Integer.MAX_VALUE : 512;
    }

    boolean probe(int units) {
        if (units > probes || !work.probe(units)) return false;
        probes -= units;
        return true;
    }

    boolean maintain() {
        if (maintenance == 0 || !work.maintenance(1)) return false;
        maintenance--;
        return true;
    }
}
