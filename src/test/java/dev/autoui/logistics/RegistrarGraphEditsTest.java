package dev.autoui.logistics;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static dev.autoui.logistics.registry.RegistrarRegistry.GLOBAL;
import static org.junit.jupiter.api.Assertions.*;

class RegistrarGraphEditsTest {
    private static final UUID OWNER = new UUID(0, 1), ID = new UUID(0, 2);
    private static final UUID CONTROLLER = new UUID(0, 10);
    private static final ResourceLocation BARREL = ResourceLocation.withDefaultNamespace("barrel");
    private static final BlockPos START = new BlockPos(0, 64, 0);

    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void controlRelayWithAnOldTransportDraftCanStillBeAddedAsAGate() {
        var owner = host(new LiveLineData());
        var line = owner.active();
        var relay = new Device(ID, line.id, START, Direction.NORTH,
                dev.autoui.canvas.blueprint.WorkflowBlueprint.RELAY_BLOCK, false, Map.of())
                .withPorts(line.id, RegistrarPorts.EMPTY.with(0, DagGraph.Port.BOTH));
        owner.registrar.put(relay);
        var edit = new RegistrarGraphEdits.Batch(owner);
        edit.attach(line, -1, relay, false);
        assertTrue(edit.commit());
        assertTrue(line.dag.devices.get(0).relay());
        assertTrue(line.dag.graph.ports().isEmpty());
        assertEquals(RegistrarPorts.EMPTY, owner.registrar.device(ID).ports(line.id));
    }

    @Test
    void failedSecondLineLeavesFirstLineAndCanonicalBindingUnchanged() {
        var fixture = new Fixture();
        var first = fixture.first.dag;
        var second = fixture.second.dag;
        var current = fixture.owner.registrar.device(ID);
        var impossible = current.withBinding(START.east(150), Direction.SOUTH, false);
        var batch = new RegistrarGraphEdits.Batch(fixture.owner);
        assertThrows(IllegalArgumentException.class, () -> batch.update(current, impossible));
        assertSame(first, fixture.first.dag);
        assertSame(second, fixture.second.dag);
        assertSame(current, fixture.owner.registrar.device(ID));
        assertEquals(3, fixture.second.dag.pendingCount());
    }

    @Test
    void aRevisionChangeOnTheSecondLineRefusesTheWholeStagedBatch() {
        var fixture = new Fixture();
        var first = fixture.first.dag;
        var second = fixture.second.dag;
        var device = fixture.owner.registrar.device(ID);
        var batch = new RegistrarGraphEdits.Batch(fixture.owner);
        batch.update(device, device.withBinding(START.north(), Direction.WEST, false));

        fixture.second.installGraph(second);
        assertThrows(RegistrarGraphEdits.Rejected.class, batch::commit);
        assertSame(first, fixture.first.dag);
        assertSame(second, fixture.second.dag);
        assertSame(device, fixture.owner.registrar.device(ID));
        assertEquals(3, fixture.second.pendingCount());
    }

    @Test
    void aStagedRegistrarChangeOnlyRetainsTheRemainingEscrow() {
        var fixture = new Fixture();
        var device = fixture.owner.registrar.device(ID);
        var batch = new RegistrarGraphEdits.Batch(fixture.owner);
        batch.update(device, device.withBinding(START.north(), Direction.WEST, false));

        // Two units can be delivered through the unchanged live generation while checking placement.
        fixture.second.dag.edge(7).pending.shrink(2);
        assertTrue(batch.commit());
        assertEquals(1, fixture.second.pendingCount(), "publishing the rebind cannot restore already delivered stock");
    }

    @Test
    void lossAndRebindKeepLogicalRouteEscrowAndRunningIntentInBothCanvases() {
        var fixture = new Fixture();
        var current = fixture.owner.registrar.device(ID);
        var logical = fixture.second.dag.graph;
        var lost = current.withBinding(START, Direction.NORTH, true);
        var mark = new RegistrarGraphEdits.Batch(fixture.owner);
        mark.update(current, lost);
        mark.commit();
        fixture.owner.registrar.put(lost);
        assertTrue(fixture.first.dag.devices.get(0).lost());
        assertTrue(fixture.second.dag.devices.get(0).lost());

        var moved = lost.withBinding(START.north(), Direction.WEST, false);
        var rebind = new RegistrarGraphEdits.Batch(fixture.owner);
        rebind.update(lost, moved);
        rebind.commit();
        fixture.owner.registrar.put(moved);
        assertEquals(START.north(), fixture.first.dag.devices.get(0).pos());
        assertEquals(Direction.WEST, fixture.second.dag.devices.get(0).frontFace());
        assertEquals(logical, fixture.second.dag.graph);
        assertEquals(3, fixture.second.dag.edge(7).pending.getCount());
        assertTrue(fixture.second.running && fixture.second.desiredRunning);
        assertEquals(2, RegistrarGraphEdits.refs(fixture.owner).get(ID).size());
    }

    @Test
    void removingPrimaryPromotesMemberAndKeepsTheNamedArrayAndLogicalNode() {
        var data = new LiveLineData();
        var owner = host(data);
        var line = owner.active();
        var array = owner.registrar.scope(line.id).createArray("Bank");
        var primary = new Device(ID, line.id, START, Direction.NORTH, BARREL, false, Map.of());
        var second = new Device(new UUID(0, 3), line.id, START.north(), Direction.SOUTH, BARREL, false, Map.of());
        for (var device : List.of(primary, second)) {
            var batch = new RegistrarGraphEdits.Batch(owner);
            batch.attach(line, array.id(), device, false);
            batch.commit();
            owner.registrar.put(device);
        }
        var remove = new RegistrarGraphEdits.Batch(owner);
        remove.detach(line, primary);
        remove.commit();
        assertEquals(second.id(), line.dag.devices.get(0).deviceId());
        assertEquals(0, owner.registrar.scope(line.id).array(array.id()).node());
        assertEquals(0, RegistrarGraphEdits.refs(owner).get(second.id()).getFirst().member());
    }

    @Test
    void movingAnExistingWiredPrimaryToAnArrayDoesNotDeleteItsRoute() {
        var fixture = new Fixture();
        fixture.second.dag.edge(7).pending = ItemStack.EMPTY;
        var scope = fixture.owner.registrar.scope(fixture.second.id);
        var array = scope.createArray("Destination");
        var other = new Device(new UUID(0, 3), fixture.second.id, START.south(), Direction.EAST, BARREL, false, Map.of());
        var place = new RegistrarGraphEdits.Batch(fixture.owner);
        place.attach(fixture.second, array.id(), other, false);
        place.commit();
        fixture.owner.registrar.put(other);
        var before = fixture.second.dag;
        var batch = new RegistrarGraphEdits.Batch(fixture.owner);
        assertThrows(IllegalArgumentException.class,
                () -> batch.attach(fixture.second, array.id(), fixture.owner.registrar.device(ID), true));
        assertSame(before, fixture.second.dag);
        assertEquals(2, scope.array(array.id()).node());
    }

    @Test
    void namingAnExistingWiredNodeAsAnEmptyArrayKeepsItsLogicalSlot() {
        var fixture = new Fixture();
        var scope = fixture.owner.registrar.scope(fixture.second.id);
        var array = scope.createArray("Destination");
        var before = fixture.second.dag;
        var batch = new RegistrarGraphEdits.Batch(fixture.owner);
        batch.attach(fixture.second, array.id(), fixture.owner.registrar.device(ID), true);
        batch.commit();
        assertSame(before, fixture.second.dag);
        assertEquals(0, scope.array(array.id()).node());
        assertEquals(3, fixture.second.dag.pendingCount());
    }

    @Test
    void savedNativeBindingsOnlyConflictWithReservationsOfTheSameController() {
        var data = new LiveLineData();
        var owner = host(data);
        owner.registrar.put(new Device(ID, GLOBAL, START, Direction.NORTH, BARREL, false, Map.of()));
        var outsider = data.registerController(new UUID(0, 11), new UUID(0, 3), START.south());
        var foreign = new DagLineState(new DagGraph(List.of(0), List.of()),
                Map.of(0, new DagLineState.Device(START, BARREL, Direction.NORTH, Direction.NORTH)));
        owner.active().installGraph(foreign);
        outsider.active().installGraph(foreign);
        assertFalse(RegistrarGraphEdits.savedBindingsValid(owner, owner.active()));
        assertTrue(RegistrarGraphEdits.savedBindingsValid(outsider, outsider.active()));
    }

    @Test
    void aBatchThatExceedsTheCombinedRegistryStorageBudgetCannotPublishItsGraph() {
        var owner = host(new LiveLineData());
        var first = owner.active();
        assertTrue(owner.create());
        var line = owner.active();
        var names = IntStream.range(0, 12).mapToObj(i -> "\u4e2d".repeat(30) + (10 + i)).toList();
        names.forEach(owner.registrar.scope(first.id)::createTag);
        names.forEach(owner.registrar.scope(line.id)::createTag);
        var tags = Map.of(first.id, names, line.id, names.subList(0, 8));
        var longBlock = ResourceLocation.parse("test:" + "x".repeat(251));
        Device mostRecent = null;
        for (int i = 1; i < 10_000; i++) {
            var row = new Device(new UUID(1, i), GLOBAL, START.east(i), Direction.NORTH, longBlock, false, tags);
            var reason = owner.registrar.rejection(row);
            if (reason != null) {
                assertEquals("registry_storage_limit", reason);
                break;
            }
            owner.registrar.put(row);
            mostRecent = row;
        }
        assertTrue(owner.registrar.devices().size() > 1000);
        assertNotNull(mostRecent);
        owner.registrar.remove(mostRecent.id()); // Exactly one more row of this size fits.
        var second = new Device(new UUID(2, 1), GLOBAL, START, Direction.NORTH, longBlock, false, tags);
        assertNull(owner.registrar.rejection(mostRecent));
        assertNull(owner.registrar.rejection(second));
        var before = line.dag;
        var revision = line.graphRevision;
        var registryRevision = owner.registrar.revision();
        var edit = new RegistrarGraphEdits.Batch(owner);
        edit.attach(line, -1, mostRecent, false);
        edit.put(second);
        var rejection = assertThrows(RegistrarGraphEdits.Rejected.class, edit::commit);
        assertEquals("registry_storage_limit", rejection.getMessage());
        assertSame(before, line.dag);
        assertEquals(revision, line.graphRevision);
        assertEquals(registryRevision, owner.registrar.revision());
        assertNull(owner.registrar.device(mostRecent.id()));
        assertNull(owner.registrar.device(second.id()));
    }

    @Test
    void savedWorldReloadsTheLostRegistryEntryAndBothGraphReferencesTogether() {
        var fixture = new Fixture();
        var device = fixture.owner.registrar.device(ID);
        var missing = device.withBinding(START, Direction.NORTH, true);
        var loss = new RegistrarGraphEdits.Batch(fixture.owner);
        loss.update(device, missing);
        loss.commit();
        fixture.owner.registrar.put(missing);
        fixture.second.autoResume = true;

        var tag = fixture.data.save(new CompoundTag(), RegistryAccess.EMPTY);
        var loaded = LiveLineData.load(tag, RegistryAccess.EMPTY);
        var owner = loaded.findController(CONTROLLER);
        assertTrue(owner.registrar.device(ID).lost());
        assertEquals(2, RegistrarGraphEdits.refs(owner).get(ID).size());
        assertEquals("line-2", owner.active().id);
        assertTrue(owner.active().desiredRunning && !owner.active().running);
        assertEquals(3, owner.active().pendingCount());
    }

    @Test
    void sharedOwnershipChangeKeepsIndependentLossesEvenWhenTheLiveDeviceReturnsToTheSameCanvas() {
        var fixture = new Fixture();
        var owner = fixture.owner;
        var before = owner.registrar.device(ID);
        assertTrue(owner.create());
        var third = owner.active();
        var rehome = new RegistrarGraphEdits.Batch(owner);
        rehome.update(before, new Device(ID, third.id, START, Direction.NORTH, BARREL, false, Map.of()));
        rehome.commit();

        var firstLoss = fixture.first.dag.device(0, 0);
        var secondLoss = fixture.second.dag.device(0, 0);
        assertTrue(firstLoss.lost() && secondLoss.lost());
        assertNotEquals(firstLoss.deviceId(), secondLoss.deviceId());
        assertEquals(fixture.first.id, owner.registrar.device(firstLoss.deviceId()).scope());
        assertEquals(3, owner.registrar.device(secondLoss.deviceId()).ports(fixture.second.id).bytes()[0]);
        assertEquals(ID, owner.registrar.at(START).device().id());

        var shareAgain = new RegistrarGraphEdits.Batch(owner);
        var reopened = new Device(ID, GLOBAL, START, Direction.NORTH, BARREL, false, Map.of());
        shareAgain.update(owner.registrar.device(ID), reopened);
        shareAgain.attach(fixture.second, -1, reopened, false);
        shareAgain.commit();
        assertEquals(secondLoss, fixture.second.dag.device(0, 0));
        assertEquals(ID, fixture.second.dag.device(2, 0).deviceId());

        var loaded = LiveLineData.load(fixture.data.save(new CompoundTag(), RegistryAccess.EMPTY), RegistryAccess.EMPTY);
        var restored = loaded.find(CONTROLLER, fixture.second.id);
        assertTrue(restored.dag.valid());
        assertEquals(secondLoss, restored.dag.device(0, 0));
        assertEquals(ID, restored.dag.device(2, 0).deviceId());
        assertEquals(3, restored.pendingCount());
        assertEquals(ID, loaded.findController(CONTROLLER).registrar.at(START).device().id());
    }

    private static LiveLineData.PlayerLines host(LiveLineData data) {
        return data.registerController(CONTROLLER, OWNER, START.north());
    }

    private static class Fixture {
        final LiveLineData data = new LiveLineData();
        final LiveLineData.PlayerLines owner = host(data);
        final LiveLineData.Line first = owner.active();
        final LiveLineData.Line second;

        Fixture() {
            var device = new Device(ID, GLOBAL, START, Direction.NORTH, BARREL, false, Map.of());
            owner.registrar.put(device);
            var binding = new DagLineState.Device(START, BARREL, ID, Direction.NORTH, false, true);
            first.installGraph(new DagLineState(new DagGraph(List.of(0), List.of()), Map.of(0, binding)));
            owner.create();
            second = owner.active();
            owner.registrar.put(device.withPorts(second.id, RegistrarPorts.EMPTY.with(0, 3)));
            var edge = new DagGraph.Edge(7, 0, 1, List.of("minecraft:iron_ingot"), true, DagGraph.NO_RELAY,
                    MediaType.ITEM, 0, 1);
            var logical = new DagGraph(List.of(0, 1), List.of(edge),
                    List.of(new DagGraph.Port(0, MediaType.ITEM, 0), new DagGraph.Port(1, MediaType.ITEM, 1)));
            second.installGraph(new DagLineState(logical, Map.of(0, binding, 1,
                    new DagLineState.Device(START.west(), BARREL, Direction.NORTH, Direction.NORTH))));
            second.dag.edge(7).pending = new ItemStack(Items.IRON_INGOT, 3);
            second.running = second.desiredRunning = true;
        }
    }
}
