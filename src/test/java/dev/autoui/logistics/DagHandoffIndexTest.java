package dev.autoui.logistics;

import dev.autoui.logistics.DagHandoffBuffer.Storage;
import dev.autoui.logistics.DagHandoffIndex.Endpoint;
import dev.autoui.logistics.DagHandoffIndex.PortUse;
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
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.SimpleContainer;
import net.neoforged.neoforge.items.wrapper.InvWrapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static org.junit.jupiter.api.Assertions.*;

class DagHandoffIndexTest {
    private static final BlockPos BUFFER = new BlockPos(3, 64, 2);
    private static final BlockPos ANCHOR = BUFFER.south(2);
    private static final UUID VIEWER = new UUID(0, 1);
    private static final UUID HOST = new UUID(0, 10);

    @BeforeAll
    static void bootstrap() {
        LiveLineDataTest.bootstrap();
    }

    @Test
    void losingMultipleUnrelatedBindingsKeepsPeerIndexAndOldBindingViews() {
        var owner = host(new LiveLineData());
        var writer = bind(owner, BUFFER, ITEM, true, false, false);
        var reader = bind(owner, BUFFER, ITEM, false, true, true);
        var nodes = new ArrayList<>(reader.dag.graph.nodes());
        var bindings = new HashMap<>(reader.dag.devices);
        for (int i = 0; i < 500; i++) {
            int id = Integer.MAX_VALUE - i;
            nodes.add(id);
            bindings.put(id, new DagLineState.Device(unrelated(i), ResourceLocation.withDefaultNamespace("barrel"),
                    new UUID(0, id), Direction.NORTH, false, false));
        }
        var oldGraph = reader.dag.graph;
        reader.installGraph(new DagLineState(new DagGraph(nodes, oldGraph.edges(), oldGraph.ports(), oldGraph.policies(),
                reader.profile), bindings));
        var peer = visible(owner, writer).getFirst().endpoint();
        var before = reader.dag.devices;
        for (int i = 0; i < 128; i++) reader.markLost(Integer.MAX_VALUE - i, 0);
        assertSame(peer, visible(owner, writer).getFirst().endpoint(), "loss must not rebuild unaffected handoff rows");
        assertEquals(128, reader.dag.devices.values().stream().filter(DagLineState.Device::lost).count());
        assertEquals(0, before.values().stream().filter(DagLineState.Device::lost).count(), "detached history stays immutable");
        assertFalse(reader.dag.bound(unrelated(127)));
        assertTrue(reader.dag.bound(unrelated(128)));
    }

    @Test
    void directionDependsOnOppositePortsOfTheSameMediumAtTheSamePosition() {
        var owned = host(new LiveLineData());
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
    void aPeerLinkDoesNotUseAnEdgeOnAnUnmatchedFaceOfTheSameMedium() {
        var owned = host(new LiveLineData());
        var source = bind(owned, BUFFER, ITEM, true, false, false);
        var target = bind(owned, BUFFER, ITEM, false, true, true);
        var matching = target.dag.graph.edges().getFirst();
        var unmatched = new Edge(65, 0, 2, List.of(), true, -1, ITEM, 1, 0);
        var ports = new ArrayList<>(target.dag.graph.ports());
        ports.add(new Port(0, ITEM, 1));
        target.installGraph(new DagLineState(new DagGraph(target.dag.graph.nodes(), List.of(matching, unmatched),
                ports, target.dag.graph.policies(), target.profile), target.dag.devices));

        var link = visible(owned, source).getFirst();
        assertTrue(link.uses(matching));
        assertFalse(link.uses(unmatched));
    }

    @Test
    void trustedWrappersShareInventoryIdentityButNotAnEqualCapacityOrAnIndividualChestHalf() {
        var first = new SimpleContainer(27);
        var second = new SimpleContainer(27);
        var single = Storage.of(new InvWrapper(first), first, second);
        var joined = Storage.of(new InvWrapper(new CompoundContainer(first, second)), first, second);
        assertTrue(single.sharesBacking(Storage.of(new InvWrapper(first), first, second)));
        assertFalse(single.sharesBacking(Storage.of(new InvWrapper(second), first, second)));
        assertTrue(joined.sharesBacking(Storage.of(new InvWrapper(new CompoundContainer(first, second)), first, second)));
        assertFalse(joined.sharesBacking(single));
    }

    @Test
    void otherHostsAndDimensionsNeverConsumeTheVisiblePeerLimit() {
        var profile = new ExecutionProfile(32, 48, 8, ExecutionProfile.DEFAULT.allowedMedia(), true, true,
                8, 8, 1000, 4096, 20, 64, 128, 16, 1);
        var data = new LiveLineData(profile);
        var foreign = data.registerController(new UUID(0, 11), new UUID(0, 2), ANCHOR.east());
        bind(foreign, BUFFER, ITEM, false, true, false);
        var sameOwner = data.registerController(new UUID(0, 12), VIEWER, ANCHOR.west());
        bind(sameOwner, BUFFER, ITEM, false, true, false);
        var otherDimension = host(new LiveLineData(profile));
        bind(otherDimension, BUFFER, ITEM, false, true, false);
        bind(otherDimension, BUFFER, ITEM, false, true, true);

        var owned = host(data);
        var source = bind(owned, BUFFER, ITEM, true, false, false);
        var denied = bind(owned, BUFFER, ITEM, false, true, true);
        var allowed = bind(owned, BUFFER, ITEM, false, true, true);
        assertTrue(owned.handoffs.peers(source, 0, endpoint -> endpoint.line() == source ? Map.of() : independent(endpoint)).isEmpty());
        var peers = owned.handoffs.peers(source, 0, endpoint -> endpoint.line() == denied ? Map.of() : independent(endpoint));
        assertEquals(List.of(allowed), peers.stream().map(link -> link.endpoint().line()).toList());
    }

    @Test
    void installationDeletionAndReloadKeepOnlyCurrentEndpoints() {
        var data = new LiveLineData();
        var owned = host(data);
        var source = bind(owned, BUFFER, ITEM, true, false, false);
        var target = bind(owned, BUFFER, ITEM, false, true, true);
        target.installGraph(lineGraph(target.profile, BUFFER.east(), ITEM, false, true));
        assertTrue(visible(owned, source).isEmpty());
        target.installGraph(lineGraph(target.profile, BUFFER, ITEM, false, true));
        var reloaded = LiveLineData.load(data.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY)
                .findController(HOST);
        assertEquals(target.id, visible(reloaded, reloaded.byId(source.id)).getFirst().endpoint().line().id);
        owned.deleteActive();
        assertTrue(visible(owned, source).isEmpty());
    }

    @Test
    void aStoppedPeerIsPausedButRunningWithNoMediaBudgetIsBlocked() {
        var profile = new ExecutionProfile(32, 48, 8, ExecutionProfile.DEFAULT.allowedMedia(), true, true,
                8, 0, 1000, 4096, 20, 64, 128, 16, 8);
        var owned = host(new LiveLineData(profile));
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
        return owner.handoffs.peers(line, 0, DagHandoffIndexTest::independent);
    }

    private static LiveLineData.PlayerLines host(LiveLineData data) {
        return data.registerController(HOST, VIEWER, ANCHOR);
    }

    private static BlockPos unrelated(int index) {
        return ANCHOR.offset(index % 25 - 12, 2, index / 25 - 10);
    }

    private static Map<PortUse, Storage> independent(Endpoint endpoint) {
        var found = new HashMap<PortUse, Storage>();
        for (var port : endpoint.ports().keySet()) found.put(port, Storage.of(new Object(), null, null));
        return found;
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
        if (receives) edges.add(new Edge(0, 1, 0, List.of(), true, -1, type, 0, 0));
        if (sends) edges.add(new Edge(1, 0, 2, List.of(), true, -1, type, 0, 0));
        var ids = List.of(0, 1, 2);
        return new DagLineState(new DagGraph(ids, edges, ids.stream().map(id -> new Port(id, type, 0)).toList(),
                Map.of(0, new NodePolicy(true, ParallelDispatchMode.ROUND_ROBIN, List.of())), profile),
                Map.of(0, device(pos), 1, device(pos.west()), 2, device(pos.east())));
    }

    private static DagLineState.Device device(BlockPos pos) {
        return new DagLineState.Device(pos, ResourceLocation.withDefaultNamespace("barrel"), Direction.NORTH, Direction.NORTH);
    }
}
