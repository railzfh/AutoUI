package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class DagHandoffIndexTest {
    private static final BlockPos BUFFER = new BlockPos(3, 64, 2);
    private static final UUID VIEWER = new UUID(0, 1);

    @BeforeAll
    static void bootstrap() {
        LiveLineDataTest.bootstrap();
    }

    @Test
    void directionDependsOnOppositePortsOfTheSameMediumAtTheSamePosition() {
        var data = new LiveLineData();
        var owned = data.editLines(VIEWER);
        var first = bind(owned, BUFFER, ITEM, true, false, false);
        var second = bind(owned, BUFFER, ITEM, false, true, true);
        bind(owned, BUFFER, FLUID, false, true, true);
        bind(owned, BUFFER.south(), ITEM, false, true, true);
        assertEquals("DOWNSTREAM", visible(owned, first).getFirst().direction().name());
        assertEquals("UPSTREAM", visible(owned, second).getFirst().direction().name());
        assertEquals(1, visible(owned, first).size());

        first.installGraph(lineGraph(first.profile, BUFFER, ITEM, true, true));
        second.installGraph(lineGraph(second.profile, BUFFER, ITEM, true, true));
        assertEquals("BIDIRECTIONAL", visible(owned, first).getFirst().direction().name());
    }

    @Test
    void otherOwnersAndDimensionsNeverConsumeTheVisiblePeerLimit() {
        var profile = new ExecutionProfile(32, 48, 8, ExecutionProfile.DEFAULT.allowedMedia(), true, true,
                8, 8, 1000, 4096, 20, 64, 128, 16, 1);
        var data = new LiveLineData(profile);
        var foreign = data.editLines(new UUID(0, 2));
        bind(foreign, BUFFER, ITEM, false, true, false);
        var otherDimension = new LiveLineData(profile).editLines(VIEWER);
        bind(otherDimension, BUFFER, ITEM, false, true, false);
        bind(otherDimension, BUFFER, ITEM, false, true, true);

        var owned = data.editLines(VIEWER);
        var source = bind(owned, BUFFER, ITEM, true, false, false);
        var denied = bind(owned, BUFFER, ITEM, false, true, true);
        var allowed = bind(owned, BUFFER, ITEM, false, true, true);
        assertTrue(owned.handoffs.peers(source, 0, endpoint -> endpoint.line() != source).isEmpty());
        var peers = owned.handoffs.peers(source, 0, endpoint -> endpoint.line() != denied);
        assertEquals(List.of(allowed), peers.stream().map(link -> link.endpoint().line()).toList());
    }

    @Test
    void installationDeletionAndReloadKeepOnlyCurrentEndpoints() {
        var data = new LiveLineData();
        var owned = data.editLines(VIEWER);
        var source = bind(owned, BUFFER, ITEM, true, false, false);
        var target = bind(owned, BUFFER, ITEM, false, true, true);
        target.installGraph(lineGraph(target.profile, BUFFER.east(), ITEM, false, true));
        assertTrue(visible(owned, source).isEmpty());
        target.installGraph(lineGraph(target.profile, BUFFER, ITEM, false, true));
        var reloaded = LiveLineData.load(data.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY)
                .findLines(VIEWER);
        assertEquals(target.id, visible(reloaded, reloaded.byId(source.id)).getFirst().endpoint().line().id);
        owned.deleteActive();
        assertTrue(visible(owned, source).isEmpty());
    }

    @Test
    void aStoppedPeerIsPausedButRunningWithNoMediaBudgetIsBlocked() {
        var profile = new ExecutionProfile(32, 48, 8, ExecutionProfile.DEFAULT.allowedMedia(), true, true,
                8, 0, 1000, 4096, 20, 64, 128, 16, 8);
        var owned = new LiveLineData(profile).editLines(VIEWER);
        var source = bind(owned, BUFFER, ITEM, true, false, false);
        var target = bind(owned, BUFFER, ITEM, false, true, true);
        var link = visible(owned, source).getFirst();
        assertEquals("PAUSED", DagHandoffView.peer(null, link).state());
        assertEquals("NONE", DagHandoffView.peer(null, link).reason());
        target.running = true;
        assertEquals("BLOCKED", DagHandoffView.peer(null, link).state());
        assertEquals("NO_ENABLED_EDGE", DagHandoffView.peer(null, link).reason());
    }

    private static List<DagHandoffIndex.Link> visible(LiveLineData.PlayerLines owner, LiveLineData.Line line) {
        return owner.handoffs.peers(line, 0, endpoint -> true);
    }

    private static LiveLineData.Line bind(LiveLineData.PlayerLines owner, BlockPos pos, MediaType type, boolean receives,
                                          boolean sends, boolean create) {
        if (create) assertTrue(owner.create());
        var line = owner.active();
        line.installGraph(lineGraph(line.profile, pos, type, receives, sends));
        return line;
    }

    private static DagLineState lineGraph(ExecutionProfile profile, BlockPos pos, MediaType type,
                                          boolean receives, boolean sends) {
        var edges = new ArrayList<Edge>();
        if (receives) edges.add(new Edge(0, 1, 0, List.of(), true, -1, type, 2, 2));
        if (sends) edges.add(new Edge(1, 0, 2, List.of(), true, -1, type, 2, 2));
        var ids = List.of(0, 1, 2);
        return new DagLineState(new DagGraph(ids, edges, ids.stream().map(id -> new Port(id, type, 2)).toList(),
                Map.of(0, new NodePolicy(true, ParallelDispatchMode.ROUND_ROBIN, List.of())), profile),
                Map.of(0, device(pos), 1, device(pos.west()), 2, device(pos.east())));
    }

    private static DagLineState.Device device(BlockPos pos) {
        return new DagLineState.Device(pos, ResourceLocation.withDefaultNamespace("barrel"), Direction.NORTH, Direction.NORTH);
    }
}
