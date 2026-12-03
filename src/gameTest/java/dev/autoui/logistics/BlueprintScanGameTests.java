package dev.autoui.logistics;

import com.mojang.authlib.GameProfile;
import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.MissingReason;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Role;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.SlotRequirement;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.MediaAction;
import dev.autoui.logistics.LiveLineNetwork.MediaRequest;
import dev.autoui.logistics.media.MediaKind;
import dev.autoui.logistics.media.MediaLinkService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.minecraft.world.level.material.Fluids.WATER;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class BlueprintScanGameTests {
    private static final Map<BlockPos, EnergyStorage> ENERGY = new HashMap<>();
    private static final Map<BlockPos, FluidTank> FLUID = new HashMap<>();

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.EnergyStorage.BLOCK,
                (level, pos, state, entity, side) -> side == null || side == Direction.NORTH ? ENERGY.get(pos) : null,
                Blocks.DROPPER, Blocks.DISPENSER);
        event.registerBlock(Capabilities.FluidHandler.BLOCK,
                (level, pos, state, entity, side) -> side == null || side == Direction.NORTH ? FLUID.get(pos) : null,
                Blocks.HOPPER, Blocks.TRAPPED_CHEST);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK,
                (level, pos, state, entity, side) -> side == null ? ENERGY.get(pos) : null, Blocks.BEACON);
    }

    @GameTest(template = "line_test")
    public static void blueprintIncludes64InThreeDimensionsButExcludes65AndDoesNotLoadChunks(GameTestHelper helper) {
        var anchor = new BlockPos(2_000_007, 100, 2_000_007);
        helper.getLevel().getChunk(anchor);
        try (var fixture = new Fixture(helper, anchor)) {
            var edge = fixture.put(anchor.above(64), Blocks.BARREL);
            fixture.put(anchor.above(65), Blocks.CHEST);
            var unloaded = anchor.east(32);
            helper.assertFalse(fixture.level.hasChunkAt(unloaded), "neighbor chunk starts unloaded inside the scan radius");
            var preview = fixture.scan(slot("edge", Role.TARGET, "barrel"), slot("outside", Role.SOURCE, "chest"));
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "out-of-range chest cannot complete the preview");
            helper.assertValueEqual(preview.slots().getFirst().placement().pos(), edge, "64 blocks is included");
            helper.assertValueEqual(preview.slots().getLast().missing(), MissingReason.COMPATIBLE_DEVICES_EXHAUSTED,
                    "65 blocks is excluded and the only compatible device is already claimed");
            helper.assertFalse(fixture.level.hasChunkAt(unloaded), "scan acquired no new chunk");
            helper.assertTrue(fixture.line.source == null && fixture.line.target == null, "scan did not write endpoints");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintRequiresOwnedControllerAndDoesNotProbeProtectedLootLockedOrUnsidedDevices(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var guest = new Owner(fixture.level);
            helper.assertFalse(guest.hasPermissions(1), "fixture guest has level-zero permissions");
            helper.assertValueEqual(guest.gameMode.getGameModeForPlayer(), GameType.SURVIVAL, "fixture is in survival");
            var guestLine = fixture.data.editLines(guest.getUUID());
            guestLine.controllerPos = fixture.anchor;
            var request = new ScanRequest(UUID.randomUUID(), guestLine.active().id, List.of(slot("chest", Role.SOURCE, "chest")));
            helper.assertValueEqual(BlueprintScanService.scan(guest, request).status(), Status.CONTROLLER_REQUIRED,
                    "pointing to another player's loaded controller grants no scan authority");
            var locked = fixture.put(fixture.anchor.west(), Blocks.CHEST);
            var inventory = (ChestBlockEntity) fixture.level.getBlockEntity(locked);
            var tag = inventory.saveWithoutMetadata(fixture.level.registryAccess());
            tag.putString("Lock", "Fixture key");
            inventory.loadWithComponents(tag, fixture.level.registryAccess());
            fixture.owner.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND,
                    new ItemStack(Items.PAPER));
            fixture.owner.getMainHandItem().set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                    Component.literal("Fixture key"));
            helper.assertTrue(!net.minecraft.world.LockCode.NO_LOCK.equals(inventory.lockKey) && inventory.canOpen(fixture.owner),
                    "the fixture chest is locked but the player has its key");
            var loot = fixture.put(fixture.anchor.east(), Blocks.CHEST);
            var lootChest = (ChestBlockEntity) fixture.level.getBlockEntity(loot);
            lootChest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON, 1);
            fixture.owner.denied = fixture.put(fixture.anchor.north(), Blocks.BARREL);
            var unsided = fixture.put(fixture.anchor.south(), Blocks.BEACON);
            ENERGY.put(unsided, new EnergyStorage(8000, 8000, 8000, 4000));

            var preview = fixture.scan(slot("item", Role.SOURCE, "chest"), slot("energy", Role.ENERGY_SOURCE, "beacon"));
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "no forbidden endpoint may become a proposal");
            helper.assertValueEqual(preview.slots().getFirst().missing(), MissingReason.NO_COMPATIBLE_DEVICE,
                    "locked, protected and lootable containers cannot be assigned");
            helper.assertValueEqual(preview.slots().getLast().missing(), MissingReason.NO_COMPATIBLE_DEVICE,
                    "an unsided-only FE capability cannot be assigned");
            helper.assertValueEqual(lootChest.getLootTable(), BuiltInLootTables.SIMPLE_DUNGEON, "scan leaves loot unopened");
            helper.assertValueEqual(fixture.scan(slot("again", Role.SOURCE, "chest")).status(), Status.THROTTLED,
                    "requests are throttled per player");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintTreatsJoinedChestsAsOneDeviceAndChecksBothHalves(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var first = fixture.put(fixture.anchor.west(), Blocks.CHEST);
            var second = fixture.put(first.west(), Blocks.CHEST);
            fixture.level.setBlockAndUpdate(first, Blocks.CHEST.defaultBlockState()
                    .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.LEFT));
            fixture.level.setBlockAndUpdate(second, Blocks.CHEST.defaultBlockState()
                    .setValue(ChestBlock.FACING, Direction.SOUTH).setValue(ChestBlock.TYPE, ChestType.RIGHT));
            helper.assertValueEqual(dev.autoui.logistics.adapter.UniversalDeviceAdapter.connectedChestPartner(fixture.level, first),
                    second, "fixture chest halves are joined");
            var preview = fixture.scan(slot("first", Role.SOURCE, "chest"), slot("second", Role.TARGET, "chest"));
            helper.assertValueEqual(preview.status(), Status.INCOMPLETE, "a joined inventory cannot fill two logical slots");
            helper.assertTrue(preview.slots().getFirst().placement() != null && preview.slots().getLast().placement() == null,
                    "exactly one slot has the double chest");

            var player = new Owner(fixture.level, fixture.owner.getGameProfile());
            player.denied = second;
            var blocked = BlueprintScanService.scan(player,
                    new ScanRequest(UUID.randomUUID(), fixture.line.id, List.of(slot("chest", Role.SOURCE, "chest"))));
            helper.assertValueEqual(blocked.slots().getFirst().missing(), MissingReason.NO_COMPATIBLE_DEVICE,
                    "the accessible half cannot bypass protection of its partner");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRejectsDeviceReplacementWithoutTouchingExistingBindings(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.put(fixture.anchor.west(2), Blocks.BARREL);
            var input = fixture.put(fixture.anchor.north(2), Blocks.CHEST);
            var output = fixture.put(fixture.anchor.south(2), Blocks.TRAPPED_CHEST);
            fixture.bind(Action.BIND_SOURCE, old);
            fixture.bind(Action.BIND_TARGET, output);
            LiveLineService.start(fixture.line);
            var preview = fixture.scan(slot("src", Role.SOURCE, "chest"), slot("dst", Role.TARGET, "trapped_chest"));
            helper.assertValueEqual(preview.status(), Status.READY, "both new endpoints are previewable");
            fixture.level.removeBlock(input, false);
            fixture.level.setBlockAndUpdate(input, Blocks.CHEST.defaultBlockState());
            helper.assertValueEqual(fixture.confirm(preview, fixture.line.id), Status.DEVICE_CHANGED,
                    "a same-type replacement is not the previewed device");
            helper.assertValueEqual(fixture.line.source.pos(), old, "failed confirm preserved old binding");
            helper.assertTrue(fixture.line.running && fixture.line.desiredRunning, "failed confirm did not pause the old line");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmRejectsStaleLinePendingItemsAndForeignTokens(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            fixture.put(fixture.anchor.north(), Blocks.BARREL);
            var requirements = List.of(slot("source", Role.SOURCE, "barrel"));
            var preview = fixture.scan(requirements.getFirst());
            helper.assertValueEqual(preview.status(), Status.READY, "owner has a preview");
            var alternateConnection = new Owner(fixture.level, fixture.owner.getGameProfile());
            var confirm = new ConfirmRequest(UUID.randomUUID(), fixture.line.id, preview.token());
            helper.assertValueEqual(BlueprintScanService.confirm(alternateConnection, confirm).status(), Status.STALE_PREVIEW,
                    "a token cannot be used from another session");
            fixture.line.output.pending = new ItemStack(Items.IRON_INGOT, 3);
            fixture.owned.create();
            helper.assertValueEqual(fixture.confirm(preview, fixture.line.id), Status.STALE_LINE,
                    "the expected line must still be active");
            fixture.owned.select(fixture.line.id);
            var pendingPreview = BlueprintScanService.scan(alternateConnection,
                    new ScanRequest(UUID.randomUUID(), fixture.line.id, requirements));
            helper.assertValueEqual(pendingPreview.status(), Status.PENDING_ITEMS, "in-flight items prevent binding");
            helper.assertTrue(pendingPreview.token() == null && fixture.line.source == null, "unsafe plan has no token and never binds");
            helper.assertValueEqual(fixture.line.pendingCount(), 3, "pending inventory was not discarded");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmDoesNotOverwriteAStartedLineWithNewlyHeldItems(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.put(fixture.anchor.north(2), Blocks.CHEST);
            var output = fixture.put(fixture.anchor.south(2), Blocks.BARREL);
            fixture.bind(Action.BIND_SOURCE, old);
            fixture.bind(Action.BIND_TARGET, output);
            LiveLineService.start(fixture.line);
            var preview = fixture.scan(slot("new", Role.SOURCE, "barrel"));
            helper.assertValueEqual(preview.status(), Status.READY, "clear transfer buffers permit a preview");
            fixture.line.feed.pending = new ItemStack(Items.IRON_INGOT, 5);

            helper.assertValueEqual(fixture.confirm(preview, fixture.line.id), Status.PENDING_ITEMS,
                    "confirmation rechecks items that became held after scanning");
            helper.assertValueEqual(fixture.line.source.pos(), old, "old topology retained");
            helper.assertTrue(fixture.line.running && fixture.line.desiredRunning, "old run state retained");
            helper.assertValueEqual(fixture.line.feed.pending.getCount(), 5, "held items retained for recovery");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void blueprintConfirmReplacesTopologyAndAllChannelsStayPausedAfterReload(GameTestHelper helper) {
        try (var fixture = new Fixture(helper)) {
            var old = fixture.put(fixture.anchor.above(7), Blocks.CHEST);
            var additional = fixture.put(fixture.anchor.above(9), Blocks.CHEST);
            var output = fixture.put(fixture.anchor.east(2), Blocks.BARREL);
            var input = fixture.put(fixture.anchor.west(2), Blocks.TRAPPED_CHEST);
            var relay = fixture.put(fixture.anchor.east(4), StockRelay.BLOCK.get());
            fixture.bind(Action.BIND_SOURCE, old);
            fixture.bind(Action.BIND_TARGET, output);
            helper.assertValueEqual(LiveLineService.toggleSourceMember(fixture.owner, fixture.data, fixture.line,
                    new Endpoint(additional, Direction.NORTH)), "group_added", "old group exists");
            var fromFe = fixture.put(fixture.anchor.north(2), Blocks.DROPPER);
            var toFe = fixture.put(fixture.anchor.north(4), Blocks.DISPENSER);
            var fromFluid = fixture.put(fixture.anchor.south(2), Blocks.HOPPER);
            var toFluid = fixture.put(fixture.anchor.south(4), Blocks.TRAPPED_CHEST);
            ENERGY.put(fromFe, new EnergyStorage(10_000, 0, 10_000, 8000));
            ENERGY.put(toFe, new EnergyStorage(10_000, 10_000, 0));
            var filled = new FluidTank(4000);
            filled.setFluid(new FluidStack(WATER, 4000));
            FLUID.put(fromFluid, filled);
            FLUID.put(toFluid, new FluidTank(4000));
            var oldFe = fixture.put(fixture.anchor.above(4), Blocks.DROPPER);
            var oldFluid = fixture.put(fixture.anchor.above(6), Blocks.HOPPER);
            ENERGY.put(oldFe, new EnergyStorage(10_000, 0, 10_000, 8000));
            FLUID.put(oldFluid, filled);
            fixture.startMedia(MediaKind.ENERGY, oldFe, toFe);
            fixture.startMedia(MediaKind.FLUID, oldFluid, toFluid);
            ((net.minecraft.world.Container) fixture.level.getBlockEntity(output)).setItem(0, new ItemStack(Items.IRON_INGOT));
            fixture.line.relayThreshold = 1;
            helper.assertTrue(StockRelay.toggleArmed(fixture.level, fixture.owner, relay, fixture.data), "old relay is armed");
            helper.assertTrue(fixture.line.media.hasResumeIntent(), "old media has active intent");
            LiveLineService.start(fixture.line);
            ControllerLifecycle.toggleAutoResume(fixture.owner, fixture.data, fixture.line.id);

            var preview = fixture.scan(slot("input", Role.SOURCE, "trapped_chest"), slot("output", Role.TARGET, "barrel"),
                    slot("fe-out", Role.ENERGY_SOURCE, "dropper"), slot("fe-in", Role.ENERGY_TARGET, "dispenser"),
                    slot("fluid-out", Role.FLUID_SOURCE, "hopper"), slot("fluid-in", Role.FLUID_TARGET, "trapped_chest"));
            helper.assertValueEqual(preview.status(), Status.READY, "all requested channels have a complete match");
            helper.assertTrue(fixture.line.running && fixture.line.media.hasRunning() && fixture.line.relay != null,
                    "the read-only preview did not alter active transport");
            helper.assertValueEqual(fixture.confirm(preview, fixture.line.id), Status.APPLIED, "explicit confirm binds the plan");
            helper.assertValueEqual(fixture.line.source.pos(), input, "new physical source is installed");
            var media = fixture.line.media.snapshot(0);
            helper.assertValueEqual(media.energy().source().endpoint().y(), fromFe.getY(), "new FE source is installed");
            helper.assertValueEqual(media.fluid().source().endpoint().y(), fromFluid.getY(), "new fluid source is installed");
            helper.assertTrue(fixture.line.additionalSources.isEmpty() && fixture.line.relay == null
                    && !((StockRelay.Entity) fixture.level.getBlockEntity(relay)).isOwnedBy(fixture.owner.getUUID(), fixture.line.id),
                    "old members are removed and relay is disarmed");
            helper.assertTrue(fixture.line.autoResume && !fixture.line.running && !fixture.line.desiredRunning
                    && !fixture.line.media.hasRunning() && !fixture.line.media.hasResumeIntent(),
                    "all run states and intents are cleared while keeping the opt-in setting");
            ((ChestBlockEntity) fixture.level.getBlockEntity(input)).setItem(0, new ItemStack(Items.IRON_INGOT, 16));
            var registries = fixture.level.registryAccess();
            var reloaded = LiveLineData.load(fixture.data.save(new CompoundTag(), registries), registries);
            var storage = fixture.level.getDataStorage();
            storage.set(LiveLineData.FILE_ID, reloaded);
            try {
                FactoryScheduler.runInterval(fixture.level.getServer(), List.of());
                FactoryScheduler.runInterval(fixture.level.getServer(), List.of(fixture.owner));
                helper.assertFalse(reloaded.find(fixture.owner.getUUID()).running
                        || reloaded.find(fixture.owner.getUUID()).media.hasRunning(), "no offline or online auto-resume after reload");
                helper.assertValueEqual(((ChestBlockEntity) fixture.level.getBlockEntity(input)).getItem(0).getCount(),
                        16, "no items transferred");
                helper.assertValueEqual(ENERGY.get(toFe).getEnergyStored(), 0, "no FE transferred");
                helper.assertValueEqual(FLUID.get(toFluid).getFluidAmount(), 0, "no fluid transferred");
            } finally {
                storage.set(LiveLineData.FILE_ID, fixture.data);
            }
            helper.succeed();
        }
    }

    private static SlotRequirement slot(String id, Role role, String block) {
        return new SlotRequirement(id, role, 1, "minecraft:" + block);
    }

    private static final class Owner extends ServerPlayer {
        private BlockPos denied;
        private BlockHitResult aimed;

        Owner(ServerLevel level) { this(level, new GameProfile(UUID.randomUUID(), "blueprint-fixture")); }

        Owner(ServerLevel level, GameProfile profile) {
            super(level.getServer(), level, profile, ClientInformation.createDefault());
        }

        @Override protected int getPermissionLevel() { return 0; }
        @Override public void displayClientMessage(Component message, boolean overlay) {}
        @Override public HitResult pick(double distance, float partialTick, boolean fluids) { return aimed; }
        @Override public boolean mayInteract(Level level, BlockPos pos) {
            return !pos.equals(denied) && super.mayInteract(level, pos);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final List<BlockPos> placed = new ArrayList<>();
        final GameTestHelper helper;
        final ServerLevel level;
        final Owner owner;
        final BlockPos anchor;
        final LiveLineData data;
        final LiveLineData.PlayerLines owned;
        final LiveLineData.Line line;

        Fixture(GameTestHelper helper) {
            this(helper, helper.absolutePos(new BlockPos(3, 1, 3)).atY(130));
        }

        Fixture(GameTestHelper helper, BlockPos anchor) {
            this.helper = helper;
            this.anchor = anchor;
            level = helper.getLevel();
            owner = new Owner(level);
            var block = FactoryController.BLOCK.get();
            put(anchor, block);
            var state = level.getBlockState(anchor);
            block.setPlacedBy(level, anchor, state, owner, new ItemStack(block));
            state.useWithoutItem(level, owner, new BlockHitResult(Vec3.atCenterOf(anchor), Direction.NORTH, anchor, false));
            data = LiveLineData.get(level);
            owned = data.findLines(owner.getUUID());
            line = owned.active();
        }

        BlockPos put(BlockPos pos, Block block) {
            level.setBlockAndUpdate(pos, block.defaultBlockState());
            placed.add(pos);
            return pos;
        }

        Reply scan(SlotRequirement... slots) {
            return BlueprintScanService.scan(owner, new ScanRequest(UUID.randomUUID(), line.id, List.of(slots)));
        }

        Status confirm(Reply preview, String expectedLine) {
            return BlueprintScanService.confirm(owner, new ConfirmRequest(UUID.randomUUID(), expectedLine, preview.token())).status();
        }

        void bind(Action action, BlockPos pos) {
            helper.assertValueEqual(LiveLineService.bindEndpoint(owner, data, line, action, new Endpoint(pos, Direction.NORTH)),
                    action == Action.BIND_SOURCE ? "source_bound" : "target_bound", "old item port is bound");
        }

        void startMedia(MediaKind kind, BlockPos from, BlockPos to) {
            owner.aimed = new BlockHitResult(Vec3.atCenterOf(from), Direction.NORTH, from, false);
            media(kind, MediaAction.BIND_SOURCE);
            owner.aimed = new BlockHitResult(Vec3.atCenterOf(to), Direction.NORTH, to, false);
            media(kind, MediaAction.BIND_TARGET);
            media(kind, MediaAction.START);
        }

        private void media(MediaKind kind, MediaAction action) {
            helper.assertValueEqual(MediaLinkService.apply(owner, new MediaRequest(kind, action, line.id)),
                    MediaLinkService.Edit.UPDATED, "old media " + action);
        }

        @Override public void close() {
            for (var pos : placed.reversed()) {
                ENERGY.remove(pos);
                FLUID.remove(pos);
                level.removeBlock(pos, false);
            }
        }
    }
}
