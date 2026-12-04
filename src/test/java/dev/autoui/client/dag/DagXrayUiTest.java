package dev.autoui.client.dag;

import com.google.gson.JsonParser;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.MemberView;
import dev.autoui.logistics.DagNetwork.NodeView;
import dev.autoui.logistics.DagNetwork.PeerView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.EdgeDiagnostic;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;
import static dev.autoui.logistics.dag.MediaType.*;
import static org.junit.jupiter.api.Assertions.*;

class DagXrayUiTest {
    @Test
    void dedicatedStripDoesNotOverlapExistingControlsOrCanvas() {
        for (int width : new int[] {234, 320, 427, 640}) {
            var frame = DagLayout.frame(width, 240);
            var fitted = DagXray.fit(frame);
            var controls = DagXray.controls(frame, width);
            assertEquals(frame.inspector(), fitted.inspector());
            assertEquals(frame.toolbar(), fitted.toolbar());
            assertEquals(frame.footer(), fitted.footer());
            assertTrue(controls.toggle().bottom() < frame.toolbar().y());
            var cells = List.of(controls.filter(), controls.previous(), controls.row(), controls.next(), controls.locate());
            assertTrue(controls.row().width() >= 64, "fit a two-digit edge ID and its short English/Chinese state");
            for (var cell : cells) {
                assertTrue(cell.x() >= frame.board().x());
                assertTrue(cell.y() >= frame.board().y());
                assertTrue(cell.bottom() <= fitted.board().y(), "diagnostics belong above the canvas");
                assertTrue(cell.right() <= frame.board().right());
                assertTrue(cell.bottom() < frame.footer().y());
                for (var other : cells) if (other != cell) {
                    assertTrue(cell.right() <= other.x() || other.right() <= cell.x()
                            || cell.bottom() <= other.y() || other.bottom() <= cell.y(), "controls overlap");
                }
            }
        }
    }

    @Test
    void rowPriorityGlancesAtKnownBottlenecksAndHonorsBothFilters() {
        var reply = new Reply("line-1", true, List.of(), List.of(
                new EdgeView(1, 0, 1, List.of(), true, -1, "running", 1),
                new EdgeView(2, 0, 1, List.of(), true, -1, "empty", 0),
                new EdgeView(3, 0, 1, List.of(), true, -1, "lost", 0, FLUID, 0, 0),
                new EdgeView(4, 0, 1, List.of(), true, -1, "waiting", 0)),
                "ok", dev.autoui.logistics.dag.ExecutionProfile.DEFAULT, -1, -1, -1, Map.of(
                        1, new EdgeDiagnostic(FLOWING, 1, null), 2, new EdgeDiagnostic(STARVED, 0, null),
                        3, new EdgeDiagnostic(FAULTED, 0, null)));
        assertEquals(List.of(3, 2), DagXray.rows(reply, DagLayer.ALL, null));
        assertEquals(List.of(2), DagXray.rows(reply, DagLayer.ITEM, null));
        assertEquals(List.of(1), DagXray.rows(reply, DagLayer.ITEM, FLOWING));
        assertEquals(List.of(), DagXray.rows(reply, DagLayer.FLUID, STARVED));
    }

    @Test
    void clickingTheBannerTargetsTheDiagnosedEdgeInsteadOfTheSymptom() {
        var editor = new DagEditor("line-1");
        var symptom = new EdgeView(1, 0, 1, List.of(), true, -1, "blocked", 0);
        var root = new EdgeView(3, 1, 2, List.of(), true, -1, "blocked", 0);
        var cause = new EdgeDiagnostic.Cause(BACKPRESSURED, 3, 2, null);
        editor.receive(new Reply("line-1", true, List.of(), List.of(symptom, root), "ok"));
        DagXray.focusLocal(editor, symptom.id(), cause);
        assertEquals(3, editor.edge().id());
        assertEquals(dev.autoui.client.UiTheme.Color.ALERT, DagXray.color(new EdgeDiagnostic(BACKPRESSURED, 0, cause)));
    }

    @Test
    void aPeerRootIsRecheckedAgainstItsOwnCanvasAfterTheJump() {
        var pos = new net.minecraft.core.BlockPos(8, 20, 1);
        var peer = new dev.autoui.logistics.DagNetwork.PeerView("line-2", "Peer", 0, "DOWNSTREAM", "BLOCKED", "NONE");
        var root = new EdgeDiagnostic.Cause(BACKPRESSURED, 3, 2, new EdgeDiagnostic.Handoff(1, "line-2", 0, pos));
        var jump = new DagJump(peer, root);
        var end = new dev.autoui.logistics.DagNetwork.NodeView(2, "Sink", pos, null, null, null);
        var edge = new EdgeView(3, 0, 2, List.of(), true, -1, "blocked", 0);
        var fresh = new Reply("line-2", true, List.of(end), List.of(edge), "ok",
                dev.autoui.logistics.dag.ExecutionProfile.DEFAULT, -1, -1, 0, Map.of(3,
                new EdgeDiagnostic(BACKPRESSURED, 0, new EdgeDiagnostic.Cause(BACKPRESSURED, 3, 2, null))));
        assertEquals(3, jump.rootEdge(fresh));
        assertEquals(-1, jump.rootEdge(new Reply("line-2", true, List.of(end), List.of(edge), "ok",
                fresh.profile(), -1, -1, 0, Map.of(3, new EdgeDiagnostic(FLOWING, 4, null)))));
    }

    @Test
    void aPeerFaultOnTheSameEdgeCannotConfirmAFormerFaultAtTheOtherEndpoint() {
        var pos = new net.minecraft.core.BlockPos(8, 20, 1);
        var peer = new dev.autoui.logistics.DagNetwork.PeerView("line-2", "Peer", 0, "DOWNSTREAM", "BLOCKED", "NONE");
        var root = new EdgeDiagnostic.Cause(FAULTED, 3, 2, new EdgeDiagnostic.Handoff(1, "line-2", 0, pos));
        var end = new dev.autoui.logistics.DagNetwork.NodeView(2, "Sink", pos, null, null, null);
        var edge = new EdgeView(3, 0, 2, List.of(), true, -1, "lost", 0);
        var fresh = new Reply("line-2", true, List.of(end), List.of(edge), "ok",
                dev.autoui.logistics.dag.ExecutionProfile.DEFAULT, -1, -1, 0, Map.of(3,
                new EdgeDiagnostic(FAULTED, 0, new EdgeDiagnostic.Cause(FAULTED, 3, 0, null))));
        assertEquals(-1, new DagJump(peer, root).rootEdge(fresh));
    }

    @Test
    void worldLocateAndPeerJumpConfirmTheMemberAndNeverFallBackToThePrimary() {
        var main = new BlockPos(8, 20, 1);
        var member = new MemberView(7, main.above(), "fault", java.util.UUID.randomUUID(), net.minecraft.core.Direction.WEST, false);
        var fault = new EdgeDiagnostic.Cause(FAULTED, 3, 2, null, member.id());
        var locator = new DagXray.LocateRequest("line-2", 3, fault, member);
        var peer = new PeerView("line-2", "Peer", 0, "DOWNSTREAM", "BLOCKED", "NONE");
        var handoff = new EdgeDiagnostic.Handoff(1, peer.lineId(), peer.nodeId(), member.pos());
        var jump = new DagJump(peer, new EdgeDiagnostic.Cause(FAULTED, 3, 2, handoff, member.id()));
        var refreshed = memberFaultReply(main, member, member.id());
        assertEquals(member, locator.confirm(refreshed));
        assertEquals(3, jump.rootEdge(refreshed));

        assertNull(locator.confirm(memberFaultReply(main, new MemberView(member.id(), member.pos(), "fault",
                java.util.UUID.randomUUID(), member.frontFace(), false), member.id())));
        for (var changed : List.of(memberFaultReply(main, member, -1), memberFaultReply(main, member, 0),
                memberFaultReply(main, new MemberView(member.id(), main.above(2), "fault"), member.id()))) {
            assertNull(locator.confirm(changed));
            assertEquals(-1, jump.rootEdge(changed));
        }
    }

    private static Reply memberFaultReply(BlockPos main, MemberView member, int faultMember) {
        var node = new NodeView(2, "Sink", main, null, null, null, List.of(), false,
                ParallelDispatchMode.ROUND_ROBIN, List.of(new MemberView(0, main, "healthy"), member), List.of());
        var edge = new EdgeView(3, 0, 2, List.of(), true, -1, "lost", 0);
        var fault = new EdgeDiagnostic.Cause(FAULTED, 3, 2, null, faultMember);
        return new Reply("line-2", true, List.of(node), List.of(edge), "ok", ExecutionProfile.DEFAULT, -1, -1, 0,
                Map.of(3, new EdgeDiagnostic(FAULTED, 0, fault)));
    }

    @Test
    void measuredRatesUseSecondsOnlyForItems() {
        assertEquals("1.60", DagXray.rateNumber(ITEM, 8));
        assertEquals("10.00", DagXray.rateNumber(FLUID, 1000));
        assertEquals("40.96", DagXray.rateNumber(ENERGY, 4096));
        assertEquals("6.25", DagXray.rateNumber(CHEMICAL, 625));
        assertEquals(dev.autoui.client.UiTheme.Color.CHEMICAL, DagText.mediaColor(CHEMICAL));
    }

    @Test
    void bothCatalogsProvideEveryStateAndRateUnit() throws Exception {
        for (var language : List.of("en_us", "zh_cn")) {
            try (var input = new InputStreamReader(getClass().getResourceAsStream("/assets/autoui/lang/" + language + ".json"),
                    StandardCharsets.UTF_8)) {
                var keys = JsonParser.parseReader(input).getAsJsonObject();
                for (var state : EdgeDiagnostic.State.values()) {
                    var name = state.name().toLowerCase(Locale.ROOT);
                    assertFalse(keys.get("autoui.dag.xray.state." + name).getAsString().isBlank());
                    assertFalse(keys.get("autoui.dag.xray.short." + name).getAsString().isBlank());
                }
                for (var unit : List.of("item", "fluid", "energy", "chemical")) {
                    assertTrue(keys.get("autoui.dag.xray.rate." + unit).getAsString().contains("%1$s"));
                }
            }
        }
    }
}
