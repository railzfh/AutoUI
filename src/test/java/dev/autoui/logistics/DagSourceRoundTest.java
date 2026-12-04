package dev.autoui.logistics;

import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.media.MediaTransferStatus;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DagSourceRoundTest {
    @Test
    void oxygenCanBeClassifiedWhenTheLastObservedTankWasEmpty() {
        var oxygen = new ChemicalStack(ResourceLocation.parse("mekanism:oxygen"), 1000);
        var handler = new Tanks(1000, ChemicalStack.EMPTY);
        var port = new DagDeviceAccess.Port(Availability.AVAILABLE, handler, null, BlockPos.ZERO);
        var source = new DagSourceRound.Source(null, port, MediaType.CHEMICAL);
        assertEquals(ChemicalStack.EMPTY, source.chemical().contents(0));

        var edge = new DagGraph.Edge(Integer.MAX_VALUE, 0, 1, List.of(), true, DagGraph.NO_RELAY, MediaType.CHEMICAL, 0, 0);
        var graph = new DagGraph(List.of(0, 1), List.of(edge), List.of(
                new DagGraph.Port(0, MediaType.CHEMICAL, 0), new DagGraph.Port(1, MediaType.CHEMICAL, 0)));
        assertTrue(source.routes(oxygen, () -> graph.routeOwners(edge, oxygen)).contains(Integer.MAX_VALUE));
    }

    @Test
    void chemicalOverflowSharesTankReadsUntilAnOpaqueWrite() {
        var oxygen = new ChemicalStack(ResourceLocation.parse("mekanism:oxygen"), 2000);
        var source = new Tanks(2000, ChemicalStack.EMPTY, oxygen);
        var full = new Tanks(500, oxygen.withAmount(500));
        var output = new Tanks(2000, ChemicalStack.EMPTY);
        var port = new DagDeviceAccess.Port(Availability.AVAILABLE, source, null, BlockPos.ZERO);
        var observed = new DagSourceRound.Source(null, port, MediaType.CHEMICAL).chemical();

        assertEquals(MediaTransferStatus.BLOCKED, move(observed, full, 1000).status());
        assertEquals(1000, move(observed, output, 1000).moved());
        assertEquals(2, source.reads, "one physical read per tank across both attempts");
        assertEquals(1, source.lastExtracted, "only the stocked tank was extracted");
        assertEquals(1000, output.stacks[0].amount());

        assertEquals(1000, move(observed, output, 1500).moved());
        assertEquals(4, source.reads, "a write invalidates both tank observations, even when indexed");
        assertEquals(0, source.stacks[1].amount());
        assertEquals(2000, output.stacks[0].amount());
    }

    private static ChemicalTransfer.Result move(ChemicalPort from, ChemicalPort to, int budget) {
        return ChemicalTransfer.step(from, () -> to, budget, stack -> true, new ChemicalTransfer.Cursor(),
                ThresholdRule.NONE, ignored -> {});
    }

    private static final class Tanks implements ChemicalPort {
        private final long capacity;
        private final ChemicalStack[] stacks;
        private int reads, lastExtracted = -1;

        Tanks(long capacity, ChemicalStack... stacks) {
            this.capacity = capacity;
            this.stacks = stacks;
        }

        @Override public int tanks() { return stacks.length; }
        @Override public ChemicalStack contents(int tank) { reads++; return stacks[tank]; }
        @Override public long capacity(int tank) { return capacity; }
        @Override public ChemicalStack extract(int tank, long requested, boolean simulate) {
            var stock = stacks[tank];
            long moved = Math.min(requested, stock.amount());
            if (!simulate) {
                lastExtracted = tank;
                stacks[tank] = stock.withAmount(stock.amount() - moved);
            }
            return stock.withAmount(moved);
        }
        @Override public ChemicalStack insert(int tank, ChemicalStack offer, boolean simulate) {
            long stocked = stacks[tank].amount(), fit = Math.min(offer.amount(), capacity - stocked);
            if (!simulate) stacks[tank] = offer.withAmount(stocked + fit);
            return offer.withAmount(offer.amount() - fit);
        }
    }
}
