package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Request;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Run;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Ticket;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class HostBoundWireGameTests {
    private HostBoundWireGameTests() {}

    @GameTest(template = "line_test")
    public static void twoHostsWithTheSameLineAndRevisionRefuseStaleEdits(GameTestHelper helper) {
        var level = helper.getLevel();
        var actor = new FactoryControllerGameTests.Owner(level);
        var p1 = helper.absolutePos(new BlockPos(1, 1, 1));
        var p2 = p1.east(2);
        try {
            var first = open(helper, actor, level, p1);
            var oldToken = LiveLineNetwork.token(first);
            var stop = new Request(oldToken, UUID.randomUUID(), first.line().id, first.line().graphRevision, new Run(false));
            var empty = new WorkflowBlueprint(WorkflowBlueprint.SCHEMA_VERSION, "Empty", List.of(), List.of());
            var preview = BlueprintScanService.scan(actor, ScanRequest.forBlueprint(oldToken, UUID.randomUUID(), first.line().id, empty));
            helper.assertValueEqual(preview.status(), Status.READY, "the first host issued a real blueprint preview");
            var second = open(helper, actor, level, p2);
            second.line().graphRevision = first.line().graphRevision;
            second.line().running = true;

            helper.assertValueEqual(first.line().id, second.line().id, "the local IDs deliberately collide");
            helper.assertValueEqual(CanvasEditService.apply(actor, stop).view().diagnostic(), "stale", "host switch rejects the old stop");
            helper.assertTrue(second.line().running, "the other factory was not stopped");
            helper.assertValueEqual(BlueprintScanService.confirm(actor,
                    new ConfirmRequest(oldToken, UUID.randomUUID(), first.line().id, preview.token())).status(),
                    Status.STALE_PREVIEW, "host switch also invalidates the blueprint confirmation");
            helper.assertTrue(ControllerAccess.openLocal(actor, level, p1), "the original host can be reopened");
            helper.assertValueEqual(CanvasEditService.apply(actor, stop).view().diagnostic(), "stale", "reopening issues a fresh session");
            var reopen = ControllerAccess.activeGraph(actor);
            helper.assertTrue(CanvasEditService.apply(actor,
                    new Request(LiveLineNetwork.token(reopen), UUID.randomUUID(), reopen.line().id,
                            reopen.line().graphRevision, new Run(false))).applied(), "the fresh owner ticket works");
        } finally {
            level.removeBlock(p2, false);
            level.removeBlock(p1, false);
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void viewerReadsAndSelectsWithoutRunRecoveryConfigurationOrBlueprintWrites(GameTestHelper helper) {
        var level = helper.getLevel();
        var owner = new FactoryControllerGameTests.Owner(level);
        var viewer = new FactoryControllerGameTests.Owner(level);
        var pos = helper.absolutePos(new BlockPos(1, 1, 1));
        try {
            var graph = open(helper, owner, level, pos);
            var lines = graph.owner();
            var first = graph.line();
            helper.assertTrue(lines.create(), "second line exists");
            var persisted = lines.active();
            helper.assertValueEqual(ControllerAccess.grant(owner, graph.hostId(), viewer.getUUID(), ControllerRole.VIEWER),
                    ControllerAccess.AclResult.APPLIED, "viewer is explicitly granted read access");
            helper.assertTrue(ControllerAccess.openLocal(viewer, level, pos), "viewer may open the console");
            helper.assertTrue(ControllerAccess.selectLine(viewer, first.id), "viewer may inspect a different line");
            var host = LiveLineNetwork.token(ControllerAccess.activeGraph(viewer));
            var read = DagLineView.read(viewer, host, first.id);
            helper.assertValueEqual(first.id, read.lineId(), "read resolves the viewer's own selected line");
            helper.assertTrue(lines.active() == persisted, "the saved factory selection is unchanged");
            helper.assertTrue(ControllerAccess.activeGraph(owner).line() == first, "the owner's session is unchanged");

            first.running = true;
            var stop = new Request(host, UUID.randomUUID(), first.id, first.graphRevision, new Run(false));
            helper.assertValueEqual(CanvasEditService.apply(viewer, stop).view().diagnostic(), "denied", "viewer cannot stop");
            helper.assertTrue(first.running, "a denied stop leaves the line running");
            helper.assertValueEqual(LiveLineService.toggleAutoResume(viewer, graph.data(), first.id), "controller_required",
                    "viewer cannot toggle saved run intent");
            helper.assertFalse(first.autoResume, "run intent did not change");
            first.running = false;
            var source = pos.north();
            var destination = pos.south();
            level.setBlockAndUpdate(source, Blocks.BARREL.defaultBlockState());
            level.setBlockAndUpdate(destination, Blocks.BARREL.defaultBlockState());
            var block = ResourceLocation.withDefaultNamespace("barrel");
            var face = Direction.NORTH;
            int north = face.get3DDataValue();
            var edge = new DagGraph.Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY, MediaType.ITEM, north, north);
            first.installGraph(new DagLineState(new DagGraph(List.of(0, 1), List.of(edge),
                    List.of(new DagGraph.Port(0, MediaType.ITEM, north, DagGraph.Port.OUTPUT),
                            new DagGraph.Port(1, MediaType.ITEM, north, DagGraph.Port.INPUT))),
                    Map.of(0, new DagLineState.Device(source, block, face, face),
                            1, new DagLineState.Device(destination, block, face, face))));
            first.dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, 3);
            helper.assertFalse(LiveLineService.recover(viewer, graph.data(), first), "viewer has no recovery authority");
            helper.assertValueEqual(first.pendingCount(), 3, "the paused escrow was not released");
            first.dag.edge(0).pending = ItemStack.EMPTY;
            helper.assertValueEqual(BlueprintScanService.confirm(viewer,
                    new ConfirmRequest(host, UUID.randomUUID(), first.id, UUID.randomUUID())).status(),
                    Status.UNAUTHORIZED, "viewer cannot enter the confirm path");
            ControllerAccess.remove(owner, graph.hostId(), viewer.getUUID());
            helper.assertTrue(DagLineView.read(viewer, host, first.id).lineId() == null, "revocation clears graph reads");
        } finally {
            level.removeBlock(pos, false);
            level.removeBlock(pos.north(), false);
            level.removeBlock(pos.south(), false);
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void viewerXrayJumpFocusesThePeerWithoutChangingTheFactoryOrOwnersSelection(GameTestHelper helper) {
        try (var factory = new FactoryControllerGameTests.Fixture(helper)) {
            var buffer = factory.anchor.east();
            factory.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            try {
                var producer = factory.owned.active();
                factory.bindItems(producer, factory.source, buffer);
                helper.assertValueEqual(FactoryControllerGameTests.edit(factory.owner, producer, DagNetwork.Op.TOGGLE_HANDOFF,
                        1, -1).diagnostic(), "ok", "producer exposes the real buffer");
                var consumer = factory.createLine();
                factory.bindItems(consumer, buffer, factory.target);
                helper.assertValueEqual(FactoryControllerGameTests.edit(factory.owner, consumer, DagNetwork.Op.TOGGLE_HANDOFF,
                        0, -1).diagnostic(), "ok", "consumer connects to the same buffer");
                var viewer = new FactoryControllerGameTests.Owner(factory.level);
                helper.assertValueEqual(ControllerAccess.grant(factory.owner, factory.hostId, viewer.getUUID(), ControllerRole.VIEWER),
                        ControllerAccess.AclResult.APPLIED, "allow viewing without editing");
                helper.assertTrue(FactoryControllerGameTests.open(viewer, factory.anchor), "open the consumer canvas as viewer");
                var host = LiveLineNetwork.token(ControllerAccess.activeGraph(viewer));
                var revision = producer.graphRevision;
                var result = CanvasEditService.jump(viewer,
                        new DagNetwork.JumpRequest(host, UUID.randomUUID(), consumer.id, 0, producer.id, 1));
                helper.assertValueEqual(producer.id, result.lineId(), "the live link supplies the peer's canvas");
                helper.assertValueEqual(1, result.focusedNode(), "the peer's shared node gets focus");
                helper.assertTrue(ControllerAccess.activeGraph(viewer).line() == producer, "only the viewer navigated");
                helper.assertTrue(ControllerAccess.activeGraph(factory.owner).line() == consumer && factory.owned.active() == consumer,
                        "neither the owner nor the saved default selection moved");
                helper.assertValueEqual(revision, producer.graphRevision, "read-only navigation did not invalidate another actor's graph revision");
            } finally {
                factory.level.removeBlock(buffer, false);
            }
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void editPrecommitRejectsSelectionThatChangedAwayAndBack(GameTestHelper helper) {
        var level = helper.getLevel();
        var actor = new FactoryControllerGameTests.Owner(level);
        var pos = helper.absolutePos(new BlockPos(1, 1, 1));
        try {
            var graph = open(helper, actor, level, pos);
            var line = graph.line();
            var old = line.dag;
            var revision = line.graphRevision;
            helper.assertTrue(graph.owner().create(), "second line exists");
            var other = graph.owner().active();
            var receipt = CanvasEditService.applyExternal(actor,
                    new Ticket(LiveLineNetwork.token(graph), UUID.randomUUID(), line.id, revision),
                    (scope, current, profile) -> {
                        helper.assertTrue(ControllerAccess.selectLine(actor, other.id), "selection switched");
                        helper.assertTrue(ControllerAccess.selectLine(actor, line.id), "selection switched back");
                        return current;
                    });
            helper.assertFalse(receipt.applied(), "same line and revision cannot revive an edit");
            helper.assertTrue(line.dag == old && line.graphRevision.equals(revision), "the original graph remains unchanged");
        } finally {
            level.removeBlock(pos, false);
        }
        helper.succeed();
    }

    @GameTest(template = "line_test")
    public static void operatorRemotelyUsesTheHostDimensionWithoutMovingThePlayer(GameTestHelper helper) {
        var here = helper.getLevel();
        var remote = here.getServer().getLevel(Level.NETHER);
        helper.assertTrue(remote != null && remote != here, "the remote host has its own dimension");
        var actor = new FactoryControllerGameTests.Owner(here);
        var owner = new FactoryControllerGameTests.Owner(remote);
        var pos = helper.absolutePos(new BlockPos(1, 1, 1)).atY(90);
        remote.getChunk(pos);
        var original = remote.getBlockState(pos);
        try {
            var host = FactoryControllerGameTests.place(remote, pos, owner);
            helper.assertTrue(ControllerAccess.openRemote(actor, remote, pos) == null, "a non-operator cannot open remotely");
            actor.permission = 2;
            helper.assertTrue(ControllerAccess.openRemote(actor, remote, pos) != null, "an operator can open a loaded host");
            var graph = ControllerAccess.activeGraph(actor);
            var token = LiveLineNetwork.token(graph);
            helper.assertValueEqual(host.controllerId(), token.hostId(), "the remote physical controller owns the token");
            helper.assertValueEqual(Level.NETHER.location(), token.dimension(), "the wire carries the host dimension");
            helper.assertTrue(graph.scope().level() == remote && actor.serverLevel() == here, "opening never teleports");
            helper.assertValueEqual(graph.line().id, DagLineView.read(actor, token, graph.line().id).lineId(), "remote graph is readable");
            var forged = new HostToken(token.hostId(), token.sessionId(), here.dimension().location());
            helper.assertTrue(DagLineView.read(actor, forged, graph.line().id).lineId() == null, "actor dimension is not a valid alias");
            graph.line().autoResume = graph.line().desiredRunning = true;
            var stop = new Request(token, UUID.randomUUID(), graph.line().id, graph.line().graphRevision, new Run(false));
            helper.assertFalse(CanvasEditService.apply(actor, stop).applied(), "remote operator permission alone does not permit writes");
            helper.assertTrue(graph.line().desiredRunning, "denied remote write leaves intent unchanged");
            helper.assertTrue(ControllerAccess.openLocal(owner, remote, pos), "owner manages permissions in the host's dimension");
            helper.assertValueEqual(ControllerAccess.grant(owner, graph.hostId(), actor.getUUID(), ControllerRole.COLLABORATOR),
                    ControllerAccess.AclResult.APPLIED, "owner grants actual write permission");
            helper.assertTrue(CanvasEditService.apply(actor, stop).applied(), "granted remote collaborator may stop the exact host");
            helper.assertFalse(graph.line().desiredRunning, "the actual remote factory run intent was cleared");
        } finally {
            remote.setBlockAndUpdate(pos, original);
        }
        helper.succeed();
    }

    private static ControllerAccess.ActiveGraph open(GameTestHelper helper, ServerPlayer actor, ServerLevel level, BlockPos pos) {
        FactoryControllerGameTests.place(level, pos, actor);
        helper.assertTrue(ControllerAccess.openLocal(actor, level, pos), "open a placed controller");
        return ControllerAccess.activeGraph(actor);
    }
}
