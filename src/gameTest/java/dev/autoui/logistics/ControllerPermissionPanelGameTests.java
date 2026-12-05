package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.UUID;

import static dev.autoui.logistics.ControllerAclNetwork.Operation.GRANT;
import static dev.autoui.logistics.ControllerAclNetwork.Operation.READ;
import static dev.autoui.logistics.ControllerRole.*;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ControllerPermissionPanelGameTests {
    private static final UUID NONE = new UUID(0, 0);

    @GameTest(template = "line_test")
    public static void viewerDiagnosticsAndDeletingAnotherLineDoNotAlterTheObservedGraph(GameTestHelper helper) {
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            var first = f.owned.active();
            f.bindItems(first, f.source, f.target);
            var second = f.createLine();
            var revision = first.graphRevision;
            var viewer = new FactoryControllerGameTests.Owner(f.level);
            ControllerAccess.grant(f.owner, f.hostId, viewer.getUUID(), VIEWER);
            helper.assertTrue(FactoryControllerGameTests.open(viewer, f.anchor), "viewer opens host");
            helper.assertTrue(ControllerAccess.selectLine(viewer, first.id), "independent selection");
            var chest = (net.minecraft.world.level.block.entity.ChestBlockEntity) f.level.getBlockEntity(f.target);
            chest.lockKey = new net.minecraft.world.LockCode("Owner's test key");
            var before = first.dag.memberStatus(1, 0);
            var reply = DagLineView.read(viewer, token(viewer), first.id);
            helper.assertValueEqual(reply.blockedNode(), 1, "viewer learns why the target is unavailable");
            helper.assertValueEqual(first.dag.memberStatus(1, 0), before, "viewer-specific lock state did not change the executor");
            helper.assertValueEqual(LiveLineService.manageLine(f.data, f.owned, second, LiveLineNetwork.Action.DELETE_LINE),
                    "line_deleted", "a different canvas was deleted");
            helper.assertValueEqual(first.graphRevision, revision, "the surviving canvas kept its revision");
            helper.assertTrue(ControllerAccess.activeGraph(viewer).line() == first, "viewer remained on their canvas");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void grantsRequireTheSameOwnerSessionAndPermissionRevision(GameTestHelper helper) {
        var level = helper.getLevel();
        var owner = new FactoryControllerGameTests.Owner(level);
        var member = new FactoryControllerGameTests.Owner(level);
        var one = helper.absolutePos(new BlockPos(2, 1, 2));
        var two = one.east(2);
        FactoryControllerGameTests.place(level, one, owner);
        FactoryControllerGameTests.place(level, two, owner);
        try {
            helper.assertTrue(FactoryControllerGameTests.open(owner, one), "owner opens first controller");
            var token = token(owner);
            var initial = read(owner, token);
            var add = new ControllerAclNetwork.Request(token, initial.revision(), GRANT, member.getUUID().toString(), VIEWER);
            var applied = ControllerAclNetwork.handle(owner, add);
            helper.assertValueEqual(applied.status(), "applied", "offline UUID grant");
            helper.assertValueEqual(applied.entries().stream().map(ControllerAclNetwork.Entry::role).toList(), List.of(VIEWER),
                    "owner sees the live sheet");
            helper.assertValueEqual(ControllerAclNetwork.handle(owner, add).status(), "stale", "old sheet cannot write");
            helper.assertTrue(FactoryControllerGameTests.open(member, one), "viewer can enter the controller");
            var viewer = read(member, token(member));
            helper.assertValueEqual(viewer.status(), "denied", "viewer cannot enumerate grants");
            helper.assertTrue(viewer.entries().isEmpty(), "denied response is redacted");
            var edit = new ControllerAclNetwork.Request(token, applied.revision(), GRANT, member.getUUID().toString(), COLLABORATOR);
            helper.assertTrue(FactoryControllerGameTests.open(owner, two), "same owner opens second controller");
            helper.assertValueEqual(ControllerAclNetwork.handle(owner, edit).status(), "denied", "old panel cannot write another host");
            helper.assertTrue(read(owner, token(owner)).entries().isEmpty(), "second library has its own grants");
            helper.assertTrue(FactoryControllerGameTests.open(owner, one), "reopen first controller");
            helper.assertValueEqual(ControllerAclNetwork.handle(owner, edit).status(), "denied", "switching back does not revive a session");
            var current = token(owner);
            var saved = read(owner, current);
            var removed = ControllerAclNetwork.handle(owner, new ControllerAclNetwork.Request(current, saved.revision(),
                    GRANT, member.getUUID().toString(), DENIED));
            helper.assertValueEqual(removed.status(), "applied", "grant removed");
            helper.assertFalse(ControllerAccess.activeGraph(member).role().canRead(), "old viewer's next read is denied");
            helper.succeed();
        } finally {
            level.removeBlock(two, false);
            level.removeBlock(one, false);
        }
    }

    private static HostToken token(ServerPlayer player) {
        var graph = ControllerAccess.activeGraph(player);
        return new HostToken(graph.hostId(), graph.sessionId(), graph.scope().level().dimension().location());
    }
    private static ControllerAclNetwork.View read(ServerPlayer player, HostToken token) {
        return ControllerAclNetwork.handle(player, new ControllerAclNetwork.Request(token, NONE, READ, "", DENIED));
    }
}
