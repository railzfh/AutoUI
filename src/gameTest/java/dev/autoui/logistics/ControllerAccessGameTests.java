package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.model.Availability;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.UUID;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ControllerAccessGameTests {
    @GameTest(template = "line_test")
    public static void localRolesAndRevocationNeverTransferTheHost(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(new BlockPos(3, 1, 3));
        var owner = new Actor(level);
        var guest = new Actor(level);
        guest.permission = 2;
        guest.getAbilities().instabuild = true;
        place(level, pos, owner);
        guest.setPos(owner.position());
        try {
            helper.assertTrue(ControllerAccess.writableGraph(guest).scope() == null, "OP cannot use a direct graph");
            helper.assertFalse(ControllerAccess.openLocal(guest, level, pos), "a local OP needs a grant");
            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner can open their placed host");
            var host = ControllerAccess.activeGraph(owner).hostId();
            helper.assertValueEqual(ControllerAccess.grant(owner, host, guest.getUUID(), ControllerRole.COLLABORATOR),
                    ControllerAccess.AclResult.APPLIED,
                    "owner can grant write access");
            helper.assertTrue(ControllerAccess.openLocal(guest, level, pos), "explicit collaborator can reopen the host");
            var oldScope = ControllerAccess.writableGraph(guest).scope();
            helper.assertTrue(oldScope != null && oldScope.player() == guest && oldScope.owner().equals(owner.getUUID())
                    && oldScope.hostId().equals(host), "scope keeps actor, player-owner and host identity separate");
            helper.assertValueEqual(ControllerAccess.setTeamRole(guest, host, ControllerRole.VIEWER),
                    ControllerAccess.AclResult.DENIED,
                    "collaborator OP cannot manage permissions");
            helper.assertValueEqual(ControllerAccess.grant(owner, host, guest.getUUID(), ControllerRole.VIEWER),
                    ControllerAccess.AclResult.APPLIED,
                    "owner can downgrade an existing grant");
            helper.assertValueEqual(ControllerAccess.activeGraph(guest).role(), ControllerRole.VIEWER, "viewer reads");
            helper.assertTrue(ControllerAccess.writableGraph(guest).scope() == null && !oldScope.canWrite(),
                    "viewer and older queued authority cannot write");
            var first = ControllerAccess.activeGraph(guest);
            helper.assertValueEqual(ControllerAccess.boundReadGraph(guest, first.hostRef()).role(), ControllerRole.VIEWER,
                    "a binding can read without opening a different console");
            helper.assertTrue(ControllerAccess.boundGraph(guest, first.hostRef()).scope() == null, "a binding cannot upgrade a viewer");
            helper.assertTrue(first.owner().create(), "fixture adds a second line to the factory");
            var second = first.owner().active();
            helper.assertTrue(ControllerAccess.selectLine(guest, second.id)
                    && ControllerAccess.selectLine(guest, first.line().id), "viewer can navigate without changing the factory");
            var returned = ControllerAccess.activeGraph(guest);
            helper.assertTrue(first.sessionId().equals(returned.sessionId())
                    && !first.selectionId().equals(returned.selectionId()) && !first.scope().sameAuthority(returned.scope())
                    && returned.line() == first.line() && first.owner().active() == second,
                    "A-B-A selects the original line without reviving its old selection stamp or mutating the factory");
            helper.assertValueEqual(ControllerAccess.remove(owner, host, guest.getUUID()), ControllerAccess.AclResult.APPLIED,
                    "owner can revoke the grant");
            helper.assertValueEqual(ControllerAccess.activeGraph(guest).role(), ControllerRole.DENIED, "live session revoked");
            helper.assertValueEqual(FactoryController.loaded(level, pos).ownerId(), owner.getUUID(), "owner never changes");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void hostCubeCoversRelayCornersButNeverAChestWithAnOutsideHalf(GameTestHelper helper) {
        var level = helper.getLevel();
        var owner = new Actor(level);
        var anchor = helper.absolutePos(new BlockPos(3, 1, 3));
        var corner = anchor.offset(16, 16, 16);
        var outsideRelay = corner.above();
        var primary = anchor.offset(16, 14, 12);
        var other = primary.east();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        place(level, anchor, owner);
        level.setBlockAndUpdate(corner, StockRelay.BLOCK.get().defaultBlockState());
        level.setBlockAndUpdate(outsideRelay, StockRelay.BLOCK.get().defaultBlockState());
        level.setBlockAndUpdate(primary, chest.setValue(ChestBlock.TYPE, ChestType.LEFT));
        level.setBlockAndUpdate(other, chest.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        try {
            helper.assertTrue(ControllerAccess.openLocal(owner, level, anchor), "owner can open the host");
            var scope = ControllerAccess.writableGraph(owner).scope();
            var id = StockRelay.BLOCK.getId();
            helper.assertValueEqual(DagDeviceAccess.relayAvailability(scope,
                            new DagLineState.Device(corner, id, Direction.NORTH, Direction.NORTH)),
                    Availability.AVAILABLE, "an exact three-axis corner hosts a relay");
            helper.assertValueEqual(DagDeviceAccess.relayAvailability(scope,
                            new DagLineState.Device(outsideRelay, id, Direction.NORTH, Direction.NORTH)),
                    Availability.INACCESSIBLE, "the next block on just one axis is outside");
            helper.assertValueEqual(UniversalDeviceAdapter.connectedChestPartner(level, primary), other, "test chest is paired");
            helper.assertValueEqual(scope.check(primary), Availability.AVAILABLE, "primary half is individually in range");
            helper.assertValueEqual(UniversalDeviceAdapter.containerAccessQuietly(scope, primary),
                    Availability.INACCESSIBLE, "cross-boundary capability would expose the other half");
            helper.assertValueEqual(UniversalDeviceAdapter.containerAccessQuietly(scope, other),
                    Availability.INACCESSIBLE, "cannot bind starting from the outside half either");
            helper.succeed();
        } finally {
            for (var pos : List.of(anchor, corner, outsideRelay, primary, other)) level.removeBlock(pos, false);
        }
    }

    static void place(ServerLevel level, BlockPos pos, Actor owner) {
        owner.setPos(pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5);
        var block = FactoryController.BLOCK.get();
        var state = block.defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        block.setPlacedBy(level, pos, state, owner, new ItemStack(block));
    }

    static final class Actor extends ServerPlayer {
        int permission;

        Actor(ServerLevel level) {
            super(level.getServer(), level, new GameProfile(UUID.randomUUID(), "acl-test"), ClientInformation.createDefault());
        }

        @Override protected int getPermissionLevel() { return permission; }
    }

}
