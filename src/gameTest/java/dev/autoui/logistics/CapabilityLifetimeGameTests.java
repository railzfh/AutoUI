package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.LockCode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.EnergyStorage;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static dev.autoui.logistics.dag.MediaType.ENERGY;
import static dev.autoui.logistics.dag.MediaType.FLUID;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static dev.autoui.logistics.model.Availability.AVAILABLE;
import static dev.autoui.logistics.model.Availability.INACCESSIBLE;
import static dev.autoui.logistics.model.Availability.MISSING;
import static dev.autoui.logistics.model.Availability.UNLOADED;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;
import static net.minecraft.world.level.material.Fluids.WATER;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class CapabilityLifetimeGameTests {
    private static final Map<BlockPos, Ports> PORTS = new HashMap<>();

    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var ports = PORTS.get(pos);
            if (ports == null) return null;
            if (side == SOUTH) return ports.south;
            if (side != NORTH) return null;
            ports.itemQueries++;
            return ports.north.get();
        }, Blocks.CHEST);
        event.registerBlock(Capabilities.FluidHandler.BLOCK, (level, pos, state, entity, side) -> {
            var ports = PORTS.get(pos);
            if (ports == null || side != NORTH) return null;
            ports.fluidQueries++;
            return ports.fluid;
        }, Blocks.CHEST);
        event.registerBlock(Capabilities.EnergyStorage.BLOCK, (level, pos, state, entity, side) -> {
            var ports = PORTS.get(pos);
            if (ports == null || side != NORTH) return null;
            ports.energyQueries++;
            return ports.energy;
        }, Blocks.CHEST);
    }

    @GameTest(template = "line_test")
    public static void stockWritesReuseTheSelectedCapabilityButNotAcrossBindings(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var stock = new ItemStackHandler(64);
            var ports = expose(f, () -> stock);
            try {
                var scope = ControllerAccess.graph(f.owner, f.anchor);
                var dag = graph(f, ITEM);
                helper.assertTrue(port(scope, dag, ITEM, NORTH).handler() == stock, "warm the selected item side");
                helper.assertTrue(port(scope, dag, ITEM, SOUTH).handler() == ports.south, "keep the other side separate");
                helper.assertTrue(port(scope, dag, FLUID, NORTH).handler() == ports.fluid, "warm fluid for this side");
                helper.assertTrue(port(scope, dag, ENERGY, NORTH).handler() == ports.energy, "warm FE for this side");

                stock.setStackInSlot(0, new ItemStack(Items.IRON_INGOT, 23));
                ports.energy.receiveEnergy(7, false);
                ports.fluid.setFluid(new FluidStack(WATER, 11));
                var items = (IItemHandler) port(scope, dag, ITEM, NORTH).handler();
                helper.assertValueEqual(items.extractItem(0, 64, true).getCount(), 23, "the cached port reads live items");
                helper.assertValueEqual(((FluidTank) port(scope, dag, FLUID, NORTH).handler()).getFluidAmount(), 11,
                        "the cached port reads live fluid");
                helper.assertValueEqual(((EnergyStorage) port(scope, dag, ENERGY, NORTH).handler()).getEnergyStored(), 7,
                        "the cached port reads live FE");
                helper.assertValueEqual(List.of(ports.itemQueries, ports.fluidQueries, ports.energyQueries), List.of(1, 1, 1),
                        "stock mutations do not re-resolve any capability");

                // Graph rebuild may reuse exactly the same immutable device snapshots.
                var rebound = new DagLineState(dag.graph, dag.devices);
                helper.assertTrue(port(scope, rebound, ITEM, NORTH).handler() == stock, "new graph still resolves the real port");
                helper.assertValueEqual(ports.itemQueries, 2, "new binding generation must resolve rather than inherit the handle");
                helper.succeed();
            } finally {
                clear(f);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void warmedItemPortCannotBypassARevokedOwnerOrAReplacement(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var old = new ItemStackHandler(1);
            var ports = expose(f, () -> old);
            try {
                var scope = ControllerAccess.graph(f.owner, f.anchor);
                var dag = graph(f, ITEM);
                var warm = port(scope, dag, ITEM, NORTH);
                helper.assertTrue(warm.handler() == old && DagDeviceAccess.generationCurrent(warm), "warm the original provider");

                f.owner.spectator = true;
                helper.assertValueEqual(port(scope, dag, ITEM, NORTH).status(), INACCESSIBLE, "old scope is no authorization");
                f.owner.spectator = false;
                var chest = (ChestBlockEntity) f.level.getBlockEntity(f.source);
                chest.lockKey = new LockCode("capability-lifetime-fixture lock");
                helper.assertValueEqual(port(scope, dag, ITEM, NORTH).status(), INACCESSIBLE, "warm handles do not bypass locks");
                helper.assertValueEqual(ports.itemQueries, 1, "denied queries never invoke the provider");
                chest.lockKey = LockCode.NO_LOCK;
                helper.assertValueEqual(port(scope, dag, ITEM, NORTH).status(), AVAILABLE, "revocation is not permanent");

                var sideChange = new ItemStackHandler(1);
                ports.north = () -> sideChange;
                f.level.invalidateCapabilities(f.source);
                helper.assertFalse(DagDeviceAccess.generationCurrent(warm), "the old port is not reusable even within this turn");
                var reopened = port(scope, dag, ITEM, NORTH);
                helper.assertTrue(reopened.handler() == sideChange && DagDeviceAccess.generationCurrent(reopened),
                        "native invalidation reopens the face with a fresh generation");

                f.level.setBlockAndUpdate(f.source, Blocks.AIR.defaultBlockState());
                helper.assertValueEqual(port(scope, dag, ITEM, NORTH).status(), MISSING, "removed block has no writable port");
                helper.assertFalse(DagDeviceAccess.generationCurrent(reopened), "a removed block's generation was revoked");
                var replacement = new ItemStackHandler(1);
                ports.north = () -> replacement;
                f.level.setBlockAndUpdate(f.source, Blocks.CHEST.defaultBlockState());
                helper.assertTrue(port(scope, dag, ITEM, NORTH).handler() == replacement, "same block type does not restore old handle");
                helper.succeed();
            } finally {
                clear(f);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void capabilityLifetimeEndsAtLevelUnloadAndDoesNotLoadChunks(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            expose(f, () -> new ItemStackHandler(1));
            try {
                var scope = ControllerAccess.graph(f.owner, f.anchor);
                var warm = port(scope, graph(f, ITEM), ITEM, NORTH);
                helper.assertTrue(DagDeviceAccess.generationCurrent(warm), "warm port belongs to the attached world table");
                DagCapabilityCache.unload(new LevelEvent.Unload(f.level));
                helper.assertFalse(DagDeviceAccess.generationCurrent(warm), "level teardown revokes outstanding tokens");

                var anchor = new BlockPos(2_500_007, 100, 2_500_007);
                var far = anchor.east(9);
                f.level.getChunk(anchor);
                var actor = new FactoryControllerGameTests.Owner(f.level);
                var host = FactoryControllerGameTests.place(f.level, anchor, actor);
                try {
                    var world = ControllerAccess.world(f.level, host.controllerId(), anchor);
                    var binding = new DagLineState.Device(far, BuiltInRegistries.BLOCK.getKey(Blocks.CHEST), NORTH, NORTH);
                    var dag = new DagLineState(new DagGraph(List.of(0), List.of()), Map.of(0, binding));
                    helper.assertFalse(f.level.hasChunkAt(far), "the position inside the second controller's cube starts unloaded");
                    helper.assertValueEqual(port(world, dag, ITEM, NORTH).status(), UNLOADED, "the world probe refuses unloaded ports");
                    helper.assertFalse(f.level.hasChunkAt(far), "a capability query did not load the chunk");
                } finally {
                    f.level.removeBlock(anchor, false);
                }
                helper.succeed();
            } finally {
                clear(f);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void rotatingOpaqueWrappersStillDeliverAllEightFromTheFarSlot(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var stock = new OpaqueStock(8);
            var ports = expose(f, stock::wrapper);
            try {
                var line = f.owned.active();
                line.installGraph(graph(f, ITEM));
                f.start(line);
                var scope = ControllerAccess.graph(f.owner, f.anchor);
                for (int turn = 0; turn < 24 && stock.count != 0; turn++) {
                    f.level.invalidateCapabilities(f.source);
                    DagDispatch.run(scope, f.data, line);
                }
                helper.assertTrue(ports.itemQueries > 1, "multiple distinct capability wrappers were actually opened");
                helper.assertValueEqual(amountAtTarget(f), 8, "changing wrappers must not restart source progress");
                helper.assertValueEqual(stock.count, 0, "the full eight were extracted exactly once");
                helper.assertValueEqual(line.pendingCount(), 0, "no escrow remains");
                helper.succeed();
            } finally {
                clear(f);
            }
        }
    }

    @GameTest(template = "line_test")
    public static void opaqueSourceRecoversAll1200AfterReportingZeroOnReload(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var stock = new OpaqueStock(1200);
            var handle = stock.wrapper();
            var ports = expose(f, () -> handle);
            try {
                var line = f.owned.active();
                line.installGraph(graph(f, ITEM));
                f.start(line);
                stock.reloading = true;
                long tick = 0;
                var scope = ControllerAccess.graph(f.owner, f.anchor);
                for (int turn = 0; turn < 100; turn++, tick += 20) DagDispatch.run(scope, f.data, line, tick);
                helper.assertValueEqual(amountAtTarget(f), 0, "cached wrapper exposes zero usable stock during reload");
                helper.assertValueEqual(stock.count, 1200, "an empty probe never extracts or deletes hidden stock");

                stock.reloading = false; // No change to the handle, slot count or capability generation.
                for (int turn = 0; turn < 500 && amountAtTarget(f) < 1200; turn++, tick += 20) {
                    DagDispatch.run(scope, f.data, line, tick);
                }
                helper.assertValueEqual(amountAtTarget(f), 1200, "periodic bounded scans must rediscover all restored stock");
                helper.assertValueEqual(stock.count, 0, "no lost or duplicated source stock");
                helper.assertValueEqual(line.pendingCount(), 0, "no hidden stock left in escrow");
                helper.assertValueEqual(ports.itemQueries, 1, "recovery does not require re-resolving the capability");
                helper.succeed();
            } finally {
                clear(f);
            }
        }
    }

    private static Ports expose(Fixture f, Supplier<IItemHandler> source) {
        var ports = new Ports(source);
        PORTS.put(f.source, ports);
        f.level.invalidateCapabilities(f.source);
        return ports;
    }

    private static void clear(Fixture f) {
        PORTS.remove(f.source);
        f.level.invalidateCapabilities(f.source);
        f.owned.active().running = false;
        f.owned.active().installGraph(DagLineState.empty());
    }

    private static DagLineState graph(Fixture f, MediaType type) {
        var edge = new DagGraph.Edge(0, 0, 1, List.of(), true, DagGraph.NO_RELAY, type, 0, 0);
        var graph = new DagGraph(List.of(0, 1), List.of(edge), List.of(
                new DagGraph.Port(0, type, 0, DagGraph.Port.OUTPUT), new DagGraph.Port(1, type, 0, DagGraph.Port.INPUT)));
        var chest = BuiltInRegistries.BLOCK.getKey(Blocks.CHEST);
        return new DagLineState(graph, Map.of(
                0, new DagLineState.Device(f.source, chest, NORTH, NORTH),
                1, new DagLineState.Device(f.target, chest, NORTH, NORTH)));
    }

    private static DagDeviceAccess.Port port(ControllerAccess.ProbeScope scope, DagLineState dag, MediaType media, Direction side) {
        return DagDeviceAccess.port(scope, dag.device(0, 0), media, side, true, dag);
    }

    private static int amountAtTarget(Fixture f) {
        return ((ChestBlockEntity) f.level.getBlockEntity(f.target)).countItem(Items.IRON_INGOT);
    }

    private static final class Ports {
        private Supplier<IItemHandler> north;
        private final ItemStackHandler south = new ItemStackHandler(1);
        private final FluidTank fluid = new FluidTank(100);
        private final EnergyStorage energy = new EnergyStorage(100);
        private int itemQueries, fluidQueries, energyQueries;

        private Ports(Supplier<IItemHandler> north) { this.north = north; }
    }

    private static final class OpaqueStock {
        private int count;
        private boolean reloading;

        private OpaqueStock(int count) { this.count = count; }

        IItemHandler wrapper() {
            return new ItemStackHandler(72) {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    if (reloading || slot != 66 || count == 0) return ItemStack.EMPTY;
                    int moved = Math.min(Math.min(amount, 64), count);
                    if (!simulate) count -= moved;
                    return new ItemStack(Items.IRON_INGOT, moved);
                }

                @Override public ItemStack getStackInSlot(int slot) { return ItemStack.EMPTY; }
            };
        }
    }
}
