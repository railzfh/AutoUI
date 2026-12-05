package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Request;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Run;
import dev.autoui.logistics.productivity.CanvasEditNetwork.Ticket;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class HostBoundWireGameTests {
    private HostBoundWireGameTests() {}

    @GameTest(template = "empty")
    public static void twoHostsWithTheSameLineAndRevisionRefuseStaleEdits(GameTestHelper helper) {
        var level = helper.getLevel();
        var actor = new FactoryControllerGameTests.Owner(level);
        var p1 = helper.absolutePos(new BlockPos(1, 1, 1));
        var p2 = p1.east(2);
        try {
            var first = open(helper, actor, level, p1);
            var oldToken = LiveLineNetwork.token(first);
            var stop = new Request(oldToken, UUID.randomUUID(), first.line().id, first.line().graphRevision, new Run(false));
            var second = open(helper, actor, level, p2);
            second.line().graphRevision = first.line().graphRevision;
            second.line().running = true;

            helper.assertValueEqual(first.line().id, second.line().id, "the local IDs deliberately collide");
            helper.assertValueEqual(CanvasEditService.apply(actor, stop).view().diagnostic(), "stale", "host switch rejects the old stop");
            helper.assertTrue(second.line().running, "the other factory was not stopped");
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

    @GameTest(template = "empty")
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
            helper.assertFalse(LiveLineService.recover(viewer, graph.data(), first), "viewer has no recovery authority");
            helper.assertValueEqual(BlueprintScanService.confirm(viewer,
                    new ConfirmRequest(host, UUID.randomUUID(), first.id, UUID.randomUUID())).status(),
                    Status.UNAUTHORIZED, "viewer cannot enter the confirm path");
            ControllerAccess.remove(owner, graph.hostId(), viewer.getUUID());
            helper.assertTrue(DagLineView.read(viewer, host, first.id).lineId() == null, "revocation clears graph reads");
        } finally {
            level.removeBlock(pos, false);
        }
        helper.succeed();
    }

    @GameTest(template = "empty")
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

    @GameTest(template = "empty")
    public static void operatorRemotelyUsesTheHostDimensionWithoutMovingThePlayer(GameTestHelper helper) {
        var here = helper.getLevel();
        var remote = here.getServer().getLevel(Level.NETHER);
        helper.assertTrue(remote != null && remote != here, "the remote host has its own dimension");
        var actor = new FactoryControllerGameTests.Owner(here);
        var owner = new FactoryControllerGameTests.Owner(remote);
        var pos = helper.absolutePos(new BlockPos(1, 1, 1)).atY(90);
        remote.getChunk(pos);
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
        } finally {
            remote.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
        helper.succeed();
    }

    private static ControllerAccess.ActiveGraph open(GameTestHelper helper, ServerPlayer actor, ServerLevel level, BlockPos pos) {
        FactoryControllerGameTests.place(level, pos, actor);
        helper.assertTrue(ControllerAccess.openLocal(actor, level, pos), "open a placed controller");
        return ControllerAccess.activeGraph(actor);
    }
}
