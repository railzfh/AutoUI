package dev.autoui.logistics;

import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.ThresholdRule;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarPorts;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static net.minecraft.core.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

class RegistrarGraphTest {
    private static final ResourceLocation BARREL = ResourceLocation.withDefaultNamespace("barrel");
    private static final UUID SOURCE = new UUID(0, 1), TARGET = new UUID(0, 2), MEMBER = new UUID(0, 3);
    private static final BlockPos FROM = new BlockPos(0, 64, 0), TO = FROM.east(4);
    private static final DagGraph.Edge EDGE = new DagGraph.Edge(7, 0, 1, List.of("minecraft:iron_ingot"),
            true, DagGraph.NO_RELAY, ITEM, 0, 2, EdgeRole.NORMAL, 2,
            new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 12));

    @BeforeAll
    static void bootstrap() {
        LiveLineDataTest.bootstrap();
    }

    @Test
    void registeredEndpointsCannotUseImplicitItemFaces() {
        var bindings = line().dag.devices;
        var implicit = new DagGraph(List.of(0, 1), List.of(
                new DagGraph.Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY)));
        assertThrows(IllegalArgumentException.class, () -> new DagLineState(implicit, bindings));
    }

    @Test
    void losingAndRotatingABindingSurvivesStoreWithoutChangingLogicalEdgesOrRunIntent() {
        var line = line();
        line.running = line.desiredRunning = true;
        var before = line.dag;
        var held = new ItemStack(Items.IRON_INGOT, 7);
        before.edge(7).pending = held;
        int schedule = before.graph.scheduleIndex(7);
        before.backoff.observe(schedule, "empty", true, 8, 20);
        before.backoff.observe(schedule, "empty", true, 8, 20);
        assertEquals(2, before.backoffMultiplier(7));

        RegistrarGraph.sync(line, 1, 0, TARGET, TO, BARREL, NORTH, true, false);
        assertEquals("lost", line.dag.memberStatus(1, 0));
        assertEquals(Availability.MISSING, DagDeviceAccess.port(null, line.dag, EDGE, false).status(),
                "a lost device must never reach world capability lookup");
        assertFalse(before.device(1, 0).lost(), "detached staging must not mutate the source graph");
        assertEquals(2, before.backoffMultiplier(7));
        var saved = new CompoundTag();
        DagLineStore.write(saved, line.dag, RegistryAccess.EMPTY);
        line.installGraph(DagLineStore.read(saved, RegistryAccess.EMPTY));
        assertEquals(TARGET, line.dag.device(1, 0).deviceId());
        assertTrue(line.dag.device(1, 0).lost());
        assertTrue(ItemStack.matches(held, line.dag.edge(7).pending));

        RegistrarGraph.sync(line, 1, 0, TARGET, TO.south(3), BARREL, EAST, false, false);
        assertEquals(TO.south(3), line.dag.device(1, 0).pos());
        assertEquals(SOUTH, DagDeviceAccess.side(line.dag.device(1, 0), EDGE, false));
        assertEquals(List.of(EDGE), line.dag.graph.edges());
        assertEquals(new CanvasPosition(30, 40), line.dag.graph.position(1));
        assertTrue(ItemStack.matches(held, line.dag.edge(7).pending));
        assertTrue(line.running && line.desiredRunning);
        assertEquals(1, line.dag.backoffMultiplier(7));
    }

    @Test
    void removingPrimaryPromotesTheFirstMemberWithoutRemovingTheNodeOrItsEscrow() {
        var line = line();
        RegistrarGraph.sync(line, 1, 5, MEMBER, TO.east(), BARREL, WEST, false, true);
        line.dag.edge(7).pending = new ItemStack(Items.IRON_INGOT, 3);
        RegistrarGraph.remove(line, 1, 0);

        assertEquals(MEMBER, line.dag.device(1, 0).deviceId());
        assertNull(line.dag.device(1, 5));
        assertTrue(line.dag.device(1, 0).shared());
        assertEquals(List.of(EDGE), line.dag.graph.edges());
        assertEquals(3, line.pendingCount());
    }

    @Test
    void invalidSlotsAndUnlinksThatWouldDiscardStockLeaveTheWholeGraphUntouched() {
        var line = line();
        var before = line.dag;
        var revision = line.graphRevision;
        before.edge(7).pending = new ItemStack(Items.IRON_INGOT, 4);
        assertThrows(IllegalArgumentException.class, () ->
                RegistrarGraph.sync(line, 1, 1, MEMBER, TO.east(), ResourceLocation.withDefaultNamespace("chest"), EAST, false, false));
        assertThrows(IllegalArgumentException.class, () ->
                RegistrarGraph.sync(line, 1, 1, SOURCE, TO.east(), BARREL, EAST, false, false));
        assertThrows(IllegalArgumentException.class, () ->
                RegistrarGraph.sync(line, 1, 0, MEMBER, TO, BARREL, EAST, false, false));
        assertThrows(IllegalArgumentException.class, () -> RegistrarGraph.ports(line, 1, RegistrarPorts.EMPTY.with(2, 2)));
        assertThrows(IllegalArgumentException.class, () -> RegistrarGraph.remove(line, 1, 0));
        assertSame(before, line.dag);
        assertEquals(revision, line.graphRevision);
        assertEquals(4, line.pendingCount());
    }

    @Test
    void graphSnapshotCarriesLostAndRotatedMembersSeparately() {
        var line = line();
        RegistrarGraph.sync(line, 1, 5, MEMBER, TO.east(), BARREL, WEST, false, true);
        RegistrarGraph.sync(line, 1, 0, TARGET, TO, BARREL, NORTH, true, false);
        var reply = DagLineView.reply(null, null, line, "ok", new LiveLineService.Readiness(
                LiveLineNetwork.BlockingReason.NONE), -1);
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            DagNetwork.Reply.CODEC.encode(buffer, reply);
            var target = DagNetwork.Reply.CODEC.decode(buffer).nodes().getLast();
            assertEquals(TARGET, target.deviceId());
            assertTrue(target.lost());
            assertEquals(NORTH, target.frontFace());
            assertEquals(List.of(new DagGraph.Port(1, ITEM, 2, 1)), target.ports());
            var member = target.members().getLast();
            assertEquals(MEMBER, member.deviceId());
            assertTrue(member.shared());
            assertFalse(member.lost());
            assertEquals(WEST, member.frontFace());
        } finally {
            buffer.release();
        }
    }

    private static LiveLineData.Line line() {
        var line = new LiveLineData.Line(1, "Registered");
        RegistrarGraph.sync(line, 0, 0, SOURCE, FROM, BARREL, NORTH, false, false);
        RegistrarGraph.sync(line, 1, 0, TARGET, TO, BARREL, NORTH, false, false);
        RegistrarGraph.ports(line, 0, RegistrarPorts.EMPTY.with(0, 2));
        RegistrarGraph.ports(line, 1, RegistrarPorts.EMPTY.with(2, 1));
        var graph = line.dag.graph;
        line.installGraph(new DagLineState(new DagGraph(graph.nodes(), List.of(EDGE), graph.ports(), graph.policies(),
                Map.of(1, new CanvasPosition(30, 40)), line.profile), line.dag.devices));
        return line;
    }
}
