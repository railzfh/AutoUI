package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static dev.autoui.logistics.dag.DagGraph.NO_RELAY;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static dev.autoui.logistics.dag.MediaType.ITEM;
import static dev.autoui.logistics.dag.ThresholdRule.Mode.SOURCE_ABOVE;
import static dev.autoui.logistics.dag.ThresholdRule.Unit.ABSOLUTE;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;

@EventBusSubscriber(modid = AutoUi.ID)
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class DagOpaqueWriteGameTests {
    private record ItemPorts(IItemHandler input, IItemHandler output) {}

    private static final Map<BlockPos, ItemPorts> ITEMS = new HashMap<>();
    private static final Map<BlockPos, ChemicalPort> TANKS = new HashMap<>();
    private static final BlockCapability<ChemicalPort, Direction> CHEMICAL_CAPABILITY = BlockCapability.createSided(
            ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "opaque_write_test"), ChemicalPort.class);
    private static final ResourceLocation OXYGEN = ResourceLocation.parse("mekanism:oxygen");

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        event.registerBlock(Capabilities.ItemHandler.BLOCK, (level, pos, state, entity, side) -> {
            var ports = ITEMS.get(pos);
            return ports == null ? null : side == SOUTH ? ports.input() : side == NORTH ? ports.output() : null;
        }, Blocks.DIAMOND_BLOCK);
        event.registerBlock(CHEMICAL_CAPABILITY, (level, pos, state, entity, side) -> side == NORTH ? TANKS.get(pos) : null,
                Blocks.DIAMOND_BLOCK);
    }

    @GameTest(template = "line_test")
    public static void opaqueExtractionRevealsAnEarlierSlotToItsSibling(GameTestHelper helper) {
        extractRevealsGold(helper, false, ThresholdRule.NONE);
    }

    @GameTest(template = "line_test")
    public static void zeroExtractionStillRevealsAnEarlierSlotToItsSibling(GameTestHelper helper) {
        extractRevealsGold(helper, true, ThresholdRule.NONE);
    }

    @GameTest(template = "line_test")
    public static void thresholdedExtractionRefreshesAnAlreadyObservedSiblingSource(GameTestHelper helper) {
        extractRevealsGold(helper, true, new ThresholdRule(SOURCE_ABOVE, ABSOLUTE, 1));
    }

    private static void extractRevealsGold(GameTestHelper helper, boolean refuses, ThresholdRule rule) {
        try (var f = new Fixture(helper)) {
            var source = new ItemStackHandler(2) {
                @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    if (slot == 1 && !simulate) {
                        setStackInSlot(0, new ItemStack(Items.GOLD_INGOT, 3));
                        if (refuses) return ItemStack.EMPTY;
                    }
                    return super.extractItem(slot, amount, simulate);
                }
            };
            source.setStackInSlot(1, new ItemStack(Items.IRON_INGOT, 4));
            var iron = new ItemStackHandler();
            var gold = new ItemStackHandler();
            f.items(0, source);
            f.items(1, iron);
            f.items(2, gold);
            var ironRoute = item(0, 0, 1, List.of("minecraft:iron_ingot"), 0, rule);
            var goldRoute = item(1, 0, 2, List.of("minecraft:gold_ingot"), 0, ThresholdRule.NONE);
            if (rule.mode() == SOURCE_ABOVE) {
                f.items(3, new ItemStackHandler());
                f.start(ITEM, List.of(ironRoute, goldRoute,
                        item(2, 0, 3, List.of("minecraft:copper_ingot"), 1, ThresholdRule.NONE)));
            } else {
                f.start(ITEM, List.of(ironRoute, goldRoute));
            }

            f.turn();

            helper.assertValueEqual(iron.getStackInSlot(0).getCount(), refuses ? 0 : 4, "iron route respects the extract result");
            helper.assertValueEqual(source.getStackInSlot(1).getCount(), refuses ? 4 : 0, "iron was accounted for");
            helper.assertTrue(gold.getStackInSlot(0).is(Items.GOLD_INGOT), "same-turn sibling found the newly exposed slot");
            helper.assertValueEqual(gold.getStackInSlot(0).getCount(), 3, "gold was delivered once");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void refusedEscrowInsertRefreshesTheReceiversOtherFaceAndShape(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var output = new ItemStackHandler(1);
            var input = new ItemStackHandler(1) {
                @Override public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                    if (!simulate) {
                        output.setSize(2);
                        output.setStackInSlot(1, new ItemStack(Items.GOLD_INGOT, 3));
                    }
                    return stack;
                }
            };
            var received = new ItemStackHandler();
            f.items(0, new ItemStackHandler());
            f.items(1, new ItemPorts(input, output));
            f.items(2, new ItemStackHandler());
            f.items(3, received);
            f.start(ITEM, List.of(item(0, 1, 2, List.of("minecraft:iron_ingot"), 1, ThresholdRule.NONE),
                    item(1, 0, 1, List.of(), 0, ThresholdRule.NONE),
                    item(2, 1, 3, List.of("minecraft:gold_ingot"), 0, ThresholdRule.NONE)));
            var inbound = f.line.dag.edge(1);
            inbound.pending = new ItemStack(Items.IRON_INGOT, 4);

            f.turn();

            helper.assertValueEqual(inbound.moved, 0, "refused insertion did not count as delivery");
            helper.assertValueEqual(inbound.pending.getCount(), 4, "refused iron remains in escrow");
            helper.assertTrue(received.getStackInSlot(0).is(Items.GOLD_INGOT), "sibling read the newly exposed output slot");
            helper.assertValueEqual(received.getStackInSlot(0).getCount(), 3, "the output face delivered the gold once");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void thresholdedChemicalSiblingRoutesAfterAnEmptyTankObservation(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var source = new Tanks(new ChemicalStack(OXYGEN, 1000), ChemicalStack.EMPTY);
            var output = new Tanks(ChemicalStack.EMPTY);
            f.tanks(0, source);
            f.tanks(1, new Tanks(ChemicalStack.EMPTY));
            f.tanks(2, output);
            withChemicalCapability(() -> {
                f.start(CHEMICAL, List.of(chemical(0, List.of("mekanism:hydrogen"), ThresholdRule.NONE, EdgeFilter.NONE),
                        chemical(1, List.of("mekanism:oxygen"), new ThresholdRule(SOURCE_ABOVE, ABSOLUTE, 250), EdgeFilter.NONE)));
                f.turn();
                helper.assertValueEqual(output.contents(0).amount(), 750L, "the live threshold route delivered oxygen");
                helper.assertValueEqual(source.contents(0).amount(), 250L, "the threshold reserve remains");
            });
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void thresholdedChemicalSiblingClassifiesItsLiveSample(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var tag = ResourceLocation.parse("c:oxidizers");
            var tagged = new ChemicalStack(OXYGEN, 1000, tag::equals);
            var source = new Tanks(tagged) {
                int reads;
                boolean turning;

                @Override public ChemicalStack contents(int tank) {
                    var stock = super.contents(tank);
                    return turning && !stock.isEmpty() && ++reads > 1 ? new ChemicalStack(stock.id(), stock.amount()) : stock;
                }
            };
            var output = new Tanks(ChemicalStack.EMPTY);
            f.tanks(0, source);
            f.tanks(1, new Tanks(tagged));
            f.tanks(2, output);
            var selection = new EdgeFilter.Selection(EdgeFilter.Mode.ALLOWLIST, EdgeFilter.ComponentMode.IGNORE_COMPONENTS,
                    List.of("#c:oxidizers"));
            var filter = EdgeFilter.create(CHEMICAL, selection, DataComponentPatch.EMPTY, f.base.level.registryAccess());
            withChemicalCapability(() -> {
                f.start(CHEMICAL, List.of(chemical(0, List.of(), ThresholdRule.NONE, filter),
                        chemical(1, List.of(), new ThresholdRule(SOURCE_ABOVE, ABSOLUTE, 250), EdgeFilter.NONE)));
                source.turning = true;
                f.turn();
                helper.assertValueEqual(output.contents(0).amount(), 750L, "the live sample is no longer owned by the tag rule");
                helper.assertValueEqual(source.contents(0).amount(), 250L, "the failed earlier probe did not drain anything");
            });
            helper.succeed();
        }
    }

    private static DagGraph.Edge item(int id, int from, int to, List<String> allow, int priority, ThresholdRule rule) {
        return new DagGraph.Edge(id, from, to, allow, true, NO_RELAY, ITEM, 0, 1, EdgeRole.NORMAL, priority, rule);
    }

    private static DagGraph.Edge chemical(int id, List<String> allow, ThresholdRule rule, EdgeFilter filter) {
        return new DagGraph.Edge(id, 0, id + 1, allow, true, NO_RELAY, CHEMICAL, 0, 0, EdgeRole.NORMAL, 0, rule, filter);
    }

    private static void withChemicalCapability(Runnable operation) {
        ChemicalCapabilities.withBridge(new ChemicalCapabilities.Bridge() {
            @Override public ChemicalPort block(Level level, BlockPos pos, Direction side) {
                return level.getCapability(CHEMICAL_CAPABILITY, pos, side);
            }

            @Override public ChemicalPort block(Level level, BlockPos pos, Direction side,
                                                Function<BlockCapability<?, Direction>, Object> lookup) {
                return lookup == null ? block(level, pos, side) : (ChemicalPort) lookup.apply(CHEMICAL_CAPABILITY);
            }
        }, operation);
    }

    private static class Tanks implements ChemicalPort {
        private final ChemicalStack[] stocks;

        Tanks(ChemicalStack... stocks) { this.stocks = stocks; }

        @Override public int tanks() { return stocks.length; }
        @Override public ChemicalStack contents(int tank) { return stocks[tank]; }
        @Override public long capacity(int tank) { return 1000; }

        @Override public ChemicalStack extract(int tank, long amount, boolean simulate) {
            var stock = stocks[tank];
            long moved = Math.min(amount, stock.amount());
            if (!simulate) stocks[tank] = stock.withAmount(stock.amount() - moved);
            return stock.withAmount(moved);
        }

        @Override public ChemicalStack insert(int tank, ChemicalStack offer, boolean simulate) {
            var stock = stocks[tank];
            if (!stock.isEmpty() && !stock.id().equals(offer.id())) return offer;
            long fit = Math.min(offer.amount(), capacity(tank) - stock.amount());
            if (!simulate) stocks[tank] = offer.withAmount(stock.amount() + fit);
            return offer.withAmount(offer.amount() - fit);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final FactoryControllerGameTests.Fixture base;
        final LiveLineData.Line line;
        private final Map<Integer, DagLineState.Device> devices = new HashMap<>();

        Fixture(GameTestHelper helper) {
            base = new FactoryControllerGameTests.Fixture(helper);
            line = base.owned.active();
        }

        void items(int node, ItemStackHandler handler) { items(node, new ItemPorts(handler, handler)); }
        void items(int node, ItemPorts ports) { ITEMS.put(place(node), ports); }
        void tanks(int node, ChemicalPort port) { TANKS.put(place(node), port); }

        private BlockPos place(int node) {
            var pos = base.anchor.above(2 + node);
            base.level.setBlockAndUpdate(pos, Blocks.DIAMOND_BLOCK.defaultBlockState());
            devices.put(node, new DagLineState.Device(pos, BuiltInRegistries.BLOCK.getKey(Blocks.DIAMOND_BLOCK), SOUTH, NORTH));
            return pos;
        }

        void start(MediaType type, List<DagGraph.Edge> edges) {
            var nodes = devices.keySet().stream().sorted().toList();
            var ports = new ArrayList<DagGraph.Port>();
            for (int node : nodes) {
                ports.add(new DagGraph.Port(node, type, 0));
                if (type == ITEM) ports.add(new DagGraph.Port(node, type, 1));
            }
            var graph = new DagGraph(nodes, edges, ports, Map.of(), line.profile);
            LiveLineService.replaceGraph(base.data, line, new DagLineState(graph, devices));
            base.helper.assertTrue(LiveLineService.start(scope(), base.data, line).runnable(), "the test graph starts");
        }

        private ControllerAccess.ProbeScope scope() { return ControllerAccess.graph(base.owner, base.anchor); }
        void turn() { DagDispatch.run(scope(), base.data, line); }

        @Override public void close() {
            for (var device : devices.values()) {
                var pos = device.pos();
                ITEMS.remove(pos);
                TANKS.remove(pos);
                base.level.removeBlock(pos, false);
            }
            base.close();
        }
    }
}
