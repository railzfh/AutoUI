package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.DagNetwork.JumpRequest;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.FactoryControllerGameTests.Owner;
import dev.autoui.logistics.dag.CanvasPosition;
import dev.autoui.logistics.productivity.CanvasEditNetwork;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

import static dev.autoui.logistics.FactoryControllerGameTests.open;
import static dev.autoui.logistics.GraphGameTestEdits.token;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ServerOrchestrationGameTests {
    @GameTest(template = "line_test")
    public static void dagReadAndCanvasWriteKeepTheirOwnConnectionLimits(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.start(line);
            var edit = new DagNetwork.Request(line.id, Op.TOGGLE_EDGE, 0, -1);
            var read = new DagNetwork.Request(line.id, Op.READ, -1, -1);
            helper.assertValueEqual(DagNetwork.handleRead(f.owner, edit).diagnostic(), "invalid",
                    "a write rejected by the read entry must not consume its admission");
            helper.assertValueEqual(DagNetwork.handleRead(f.owner, read).diagnostic(), "ok", "first graph read");
            helper.assertValueEqual(DagNetwork.handleRead(f.owner, read).diagnostic(), "throttled", "same tick read");
            helper.assertTrue(line.running && line.dag.graph.edges().getFirst().enabled(), "read entry never mutates the DAG");

            var stop = canvas(f.owner, line, line.graphRevision, new CanvasEditNetwork.Run(false));
            helper.assertValueEqual(CanvasEditService.handle(f.owner, stop).view().diagnostic(), "ok", "independent write lane");
            var jump = new JumpRequest(token(f.owner), UUID.randomUUID(), line.id, 0, "line-999", 0);
            helper.assertValueEqual(DagNetwork.handleJump(f.owner, jump).diagnostic(),
                    "denied", "navigation admits independently but the forged peer is denied");
            helper.assertValueEqual(DagNetwork.handleJump(f.owner, jump).diagnostic(),
                    "throttled", "repeated navigation is still rate limited");
            helper.assertFalse(line.running, "canvas stop was applied");
            var reconnect = new Owner(f.level, f.owner.getGameProfile());
            helper.assertTrue(open(reconnect, f.anchor), "second connection opens a new session on the same controller");
            helper.assertValueEqual(DagNetwork.handleRead(reconnect, read).diagnostic(), "ok", "connection-local read limit");
            var stopFromReconnect = canvas(reconnect, line, line.graphRevision, new CanvasEditNetwork.Run(false));
            helper.assertValueEqual(CanvasEditService.handle(reconnect, stopFromReconnect).view().diagnostic(),
                    "ok", "connection-local write limit");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void anOldRevisionIsReturnedOnlyForAnAuthorizedActiveLine(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            var old = canvas(f.owner, line, new UUID(0, 42), new CanvasEditNetwork.Run(false));
            var guest = new Owner(f.level);
            helper.assertFalse(open(guest, f.anchor), "unauthorized guest cannot open the physical host");
            var rejected = CanvasEditService.apply(guest, old).view();
            helper.assertValueEqual(rejected.diagnostic(), "denied", "a foreign controller does not grant write access");
            helper.assertTrue(rejected.lineId() == null && rejected.nodes().isEmpty(), "denial must not expose an active graph");
            var badRead = DagLineView.read(guest, old.host(), line.id);
            helper.assertValueEqual(badRead.diagnostic(), "denied", "a foreign controller does not grant read access");
            helper.assertTrue(badRead.lineId() == null, "denied read carries no line");

            var conflict = CanvasEditService.apply(f.owner, old).view();
            helper.assertValueEqual(conflict.diagnostic(), "edit_conflict", "authorized active line with old revision");
            helper.assertValueEqual(conflict.revision(), line.graphRevision, "conflict carries the authoritative revision");
            f.createLine();
            var stale = CanvasEditService.apply(f.owner, old).view();
            helper.assertValueEqual(stale.diagnostic(), "stale", "an inactive line cannot use the revision-conflict path");
            helper.assertTrue(stale.lineId() == null, "stale request carries no active graph");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void canvasUndoProofIsDiscardedOnLogoutAndCannotBeUsedByAnotherConnection(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            var position = new CanvasPosition(36, 48);
            var moved = CanvasEditService.apply(f.owner,
                    canvas(f.owner, line, line.graphRevision, new CanvasEditNetwork.Move(0, position)));
            helper.assertTrue(moved.step() != null, "moving a node returns a server-issued checkpoint");
            var restore = new CanvasEditNetwork.Restore(moved.step().before());
            var undo = canvas(f.owner, line, line.graphRevision, restore);
            var reconnect = new Owner(f.level, f.owner.getGameProfile());
            helper.assertTrue(open(reconnect, f.anchor), "second connection opens the real host");
            helper.assertValueEqual(CanvasEditService.apply(reconnect, canvas(reconnect, line, line.graphRevision, restore))
                    .view().diagnostic(), "edit_conflict",
                    "a second connection cannot use the first connection's checkpoint");
            NeoForge.EVENT_BUS.post(new PlayerEvent.PlayerLoggedOutEvent(f.owner));
            helper.assertValueEqual(CanvasEditService.apply(f.owner, undo).view().diagnostic(), "denied",
                    "logout revokes the exact host session");
            helper.assertTrue(open(f.owner, f.anchor), "create a new session for the original actor");
            helper.assertValueEqual(CanvasEditService.apply(f.owner, canvas(f.owner, line, line.graphRevision, restore))
                    .view().diagnostic(), "edit_conflict",
                    "logout clears the original connection's checkpoint");
            helper.assertValueEqual(line.dag.graph.position(0), position, "refused undo leaves the world graph unchanged");
            helper.succeed();
        }
    }

    private static CanvasEditNetwork.Request canvas(ServerPlayer player, LiveLineData.Line line, UUID revision,
                                                      CanvasEditNetwork.Change change) {
        return new CanvasEditNetwork.Request(token(player), UUID.randomUUID(), line.id, revision, change);
    }
}
