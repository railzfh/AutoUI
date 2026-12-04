package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.compat.mekanism.ChemicalCapabilities;
import dev.autoui.logistics.chemical.ChemicalPort;
import dev.autoui.logistics.chemical.ChemicalStack;
import dev.autoui.logistics.chemical.ChemicalTransfer;
import dev.autoui.logistics.dag.ThresholdRule;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.AbstractList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import static dev.autoui.logistics.DagNetwork.Op.TOGGLE_HANDOFF;
import static dev.autoui.logistics.dag.MediaType.CHEMICAL;
import static net.minecraft.core.Direction.NORTH;
import static net.minecraft.core.Direction.SOUTH;
import static net.minecraft.core.Direction.WEST;

@EventBusSubscriber(modid = AutoUi.ID)
// Run separately from synthetic lifecycle fixtures; this suite requires the actual Mekanism JAR.
@GameTestHolder("autoui_mekanism")
@PrefixGameTestTemplate(false)
public final class MekanismChemicalBridgeGameTests {
    private static final Map<BlockPos, Function<Direction, Object>> PORTS = new HashMap<>();
    private static final ResourceLocation OXYGEN = ResourceLocation.parse("mekanism:oxygen");

    @SubscribeEvent
    public static void capabilities(RegisterCapabilitiesEvent event) {
        if (!ModList.get().isLoaded("mekanism")) return;
        event.registerBlock(nativeCapability(), (level, pos, state, entity, face) -> {
            var provider = PORTS.get(pos);
            return provider == null ? null : provider.apply(face);
        }, Blocks.CHEST, Blocks.BARREL);
    }

    @GameTest(template = "line_test")
    public static void configuredChemicalPortCachesTheNativeHandleButNotStock(GameTestHelper helper) {
        withMekanism(helper, f -> {
            var nativeTank = tank(null);
            var queries = new AtomicInteger();
            PORTS.put(f.source, face -> {
                if (face != NORTH) return null;
                queries.incrementAndGet();
                return nativeTank;
            });
            expose(f.target, NORTH, List.of(tank(null)));
            var line = f.owned.active();
            f.bindMedia(line, CHEMICAL);
            var scope = ControllerAccess.graph(f.owner, f.anchor);
            var edge = line.dag.ordered.getFirst();
            var warm = DagDeviceAccess.port(scope, line.dag, edge, true);
            helper.assertTrue(DagDeviceAccess.generationCurrent(warm), "Mekanism resolved through a native generation");
            int afterWarm = queries.get();
            var port = (ChemicalPort) warm.handler();
            helper.assertTrue(port.backingIdentity() == nativeTank, "the wrapper uses Mekanism's real tank");
            helper.assertTrue(port.insert(0, new ChemicalStack(OXYGEN, 23), false).isEmpty(), "the selected face accepts oxygen");

            var cached = DagDeviceAccess.port(scope, line.dag, edge, true);
            helper.assertValueEqual(((ChemicalPort) cached.handler()).contents(0).amount(), 23L, "stock is live");
            helper.assertValueEqual(queries.get(), afterWarm, "stock writes did not re-resolve Mekanism's capability");
            helper.assertTrue(cached.capabilityGeneration() == warm.capabilityGeneration(), "same native generation");

            var next = tank(null);
            PORTS.put(f.source, face -> face == NORTH ? next : null);
            f.level.invalidateCapabilities(f.source);
            helper.assertFalse(DagDeviceAccess.generationCurrent(warm), "native invalidation revokes the old tank");
            var replacement = DagDeviceAccess.port(scope, line.dag, edge, true);
            helper.assertTrue(((ChemicalPort) replacement.handler()).backingIdentity() == next,
                    "the new native handle is visible");
        });
    }

    @GameTest(template = "line_test")
    public static void distinctMekanismProxiesCannotMoveStockIntoTheirSharedTank(GameTestHelper helper) {
        withMekanism(helper, f -> {
            var sharedChanges = new AtomicInteger();
            var shared = tank(sharedChanges::incrementAndGet);
            var distinct = tank(null);
            expose(f.source, NORTH, List.of(shared));
            expose(f.target, SOUTH, List.of(shared));
            var from = port(f, f.source, NORTH);
            var alias = port(f, f.target, SOUTH);
            helper.assertTrue(from.backingIdentity() != alias.backingIdentity(), "two distinct capability proxies");
            from.insert(0, new ChemicalStack(OXYGEN, 2500), false);

            var result = move(from, alias);
            helper.assertValueEqual(result.moved(), 0L, "two proxies exposing one physical tank cannot report a move");
            helper.assertValueEqual(from.contents(0).amount(), 2500L, "shared stock remains intact");
            helper.assertValueEqual(sharedChanges.get(), 1, "the original fill is the only write");

            var line = f.owned.active();
            add(f, line, f.source, NORTH);
            add(f, line, f.target, SOUTH);
            helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, line, 0, 1, CHEMICAL, NORTH, SOUTH).diagnostic(),
                    "ok", "an explicit wire can save the player's intent");
            var scope = ControllerAccess.graph(f.owner, f.anchor);
            helper.assertValueEqual(LiveLineService.start(scope, f.data, line).diagnostic(), "denied",
                    "the line cannot start with two single-tank faces of the same physical tank");
            helper.assertFalse(line.running, "saving the wire did not enable an aliased transfer");

            expose(f.target, SOUTH, List.of(shared, distinct));
            f.level.invalidateCapabilities(f.target);
            var partial = port(f, f.target, SOUTH);
            helper.assertTrue(LiveLineService.readiness(scope, line).runnable(), "a partial alias does not reject the entire pair");
            result = move(from, partial);
            helper.assertValueEqual(result.moved(), 1000L, "the disjoint slot of a partially overlapping face can receive");
            helper.assertValueEqual(from.contents(0).amount(), 1500L, "the original tank lost only the delivered stock");
            helper.assertValueEqual(partial.contents(1).amount(), 1000L, "the distinct slot, not the alias, received stock");

            PORTS.put(f.target, face -> face == SOUTH ? tank(null) : null);
            var direct = port(f, f.target, SOUTH);
            helper.assertValueEqual(move(from, direct).moved(), 1000L, "a direct basic tank is a distinct provider");
            helper.assertValueEqual(direct.contents(0).amount(), 1000L, "the direct provider received stock");
        });
    }

    @GameTest(template = "line_test")
    public static void mekanismHandoffUsesOnlyTheTanksOnTheSelectedFaces(GameTestHelper helper) {
        withMekanism(helper, f -> {
            var buffer = f.anchor.east();
            f.level.setBlockAndUpdate(buffer, Blocks.BARREL.defaultBlockState());
            var shared = tank(null);
            var onlyNorth = tank(null);
            var onlySouth = tank(null);
            var independent = tank(null);
            var handler = dynamic(face -> switch (face) {
                case NORTH -> List.of(shared, onlyNorth);
                case SOUTH -> List.of(onlySouth, shared);
                case WEST -> new AbstractList<>() {
                    @Override public Object get(int index) {
                        if (index >= ChemicalTransfer.TANKS_PER_STEP) throw new AssertionError("identity scan exceeded its window");
                        return independent;
                    }

                    @Override public int size() { return 10_000; }
                };
                default -> throw new AssertionError("unexpected scope: " + face);
            });
            try {
                PORTS.put(buffer, face -> proxy(handler, face));
                expose(f.source, NORTH, List.of(tank(null)));
                expose(f.target, NORTH, List.of(tank(null)));
                var writer = f.owned.active();
                add(f, writer, f.source, NORTH);
                add(f, writer, buffer, NORTH);
                helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, writer, 0, 1, CHEMICAL, NORTH, NORTH).diagnostic(),
                        "ok", "connect writer");
                helper.assertValueEqual(FactoryControllerGameTests.edit(f.owner, writer, TOGGLE_HANDOFF, 1, -1).diagnostic(),
                        "ok", "mark writer buffer");
                helper.assertTrue(f.owned.create(), "create reader canvas");
                var reader = f.owned.active();
                add(f, reader, buffer, SOUTH);
                add(f, reader, f.target, NORTH);
                helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, reader, 0, 1, CHEMICAL, SOUTH, NORTH).diagnostic(),
                        "ok", "connect reader");
                helper.assertValueEqual(FactoryControllerGameTests.edit(f.owner, reader, TOGGLE_HANDOFF, 0, -1).diagnostic(),
                        "ok", "mark reader buffer");

                var peers = DagLineView.snapshot(f.owner, f.owned).nodes().getFirst().peers();
                helper.assertTrue(peers.size() == 1 && writer.id.equals(peers.getFirst().lineId()),
                        "cross-face handoff sees shared stock even at a different index");
                var north = DagHandoffBuffer.Storage.of(port(f, buffer, NORTH), null, null);
                var west = DagHandoffBuffer.Storage.of(port(f, buffer, WEST), null, null);
                helper.assertFalse(north.sharesBacking(west), "an unrelated tank on the same provider is not a handoff");

                f.start(reader);
                for (int round = 0; round < 16 && reader.dag.backoffMultiplier(0) < 8; round++) turn(f);
                helper.assertValueEqual(reader.dag.backoffMultiplier(0), 8, "empty reader is deferred");
                port(f, f.source, NORTH).insert(0, new ChemicalStack(OXYGEN, 1000), false);
                f.start(writer);
                turn(f);
                helper.assertValueEqual(port(f, buffer, SOUTH).contents(1).amount(), 1000L, "writer fills the shared tank");
                helper.assertValueEqual(port(f, f.target, NORTH).contents(0).amount(), 0L, "reader is not run recursively");
                turn(f);
                helper.assertValueEqual(port(f, f.target, NORTH).contents(0).amount(), 1000L, "shared write wakes the reader");
            } finally {
                PORTS.remove(buffer);
                f.level.removeBlock(buffer, false);
            }
        });
    }

    @GameTest(template = "line_test")
    public static void opaqueMekanismProxyCannotProveItsTankIsIndependent(GameTestHelper helper) {
        withMekanism(helper, f -> {
            var shared = tank(null);
            expose(f.source, NORTH, List.of(shared));
            var delegate = dynamic(face -> List.of(shared));
            var sided = type("api.chemical.ISidedChemicalHandler");
            var opaque = Proxy.newProxyInstance(sided.getClassLoader(), new Class<?>[]{sided}, (receiver, method, args) -> {
                try {
                    return method.invoke(delegate, args);
                } catch (InvocationTargetException failed) {
                    throw failed.getCause();
                }
            });
            PORTS.put(f.target, face -> proxy(opaque, face));
            var from = port(f, f.source, NORTH);
            from.insert(0, new ChemicalStack(OXYGEN, 2500), false);
            helper.assertValueEqual(move(from, port(f, f.target, SOUTH)).moved(), 0L,
                    "an opaque proxy can alias a known tank and cannot authorize a move");
        });
    }

    @GameTest(template = "line_test")
    public static void twoActualDynamicValvesCannotTransferIntoTheirOwnMultiblock(GameTestHelper helper) {
        helper.assertTrue(ModList.get().isLoaded("mekanism"), "this suite requires the real Mekanism JAR");
        var level = helper.getLevel();
        var min = helper.absolutePos(new BlockPos(1, 2, 1));
        var left = min.offset(0, 1, 1);
        var right = min.offset(2, 1, 1);
        var casing = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("mekanism:dynamic_tank")).defaultBlockState();
        var valve = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("mekanism:dynamic_valve")).defaultBlockState();
        for (var pos : BlockPos.betweenClosed(min, min.offset(2, 2, 2))) {
            if (!pos.equals(min.offset(1, 1, 1))) {
                level.setBlockAndUpdate(pos, pos.equals(left) || pos.equals(right) ? valve : casing);
            }
        }
        helper.startSequence().thenWaitUntil(() -> {
            helper.assertTrue(ChemicalCapabilities.block(level, left, Direction.WEST) != null
                            && ChemicalCapabilities.block(level, right, Direction.EAST) != null,
                    "both valves on the real multiblock expose chemistry");
        }).thenExecute(() -> {
            var from = ChemicalCapabilities.block(level, left, Direction.WEST);
            var to = ChemicalCapabilities.block(level, right, Direction.EAST);
            helper.assertValueEqual(from.insert(0, new ChemicalStack(OXYGEN, 2500), false).amount(), 0L, "fill the actual tank");
            helper.assertValueEqual(to.contents(0).amount(), 2500L, "the other valve exposes the same stock");
            helper.assertValueEqual(move(from, to).moved(), 0L, "different multiblock valves cannot self-transfer");
        }).thenSucceed();
    }

    @GameTest(template = "line_test")
    public static void providerLookupLinkageFailureDoesNotDisableTheMekanismBridge(GameTestHelper helper) {
        withMekanism(helper, f -> {
            expose(f.source, NORTH, List.of(tank(null)));
            PORTS.put(f.target, face -> { throw new NoClassDefFoundError("test optional provider lookup"); });
            try {
                ChemicalCapabilities.block(f.level, f.target, NORTH);
                helper.fail("provider lookup failure should mark this endpoint unusable");
            } catch (RuntimeException failure) {
                helper.assertTrue(failure.getCause() instanceof NoClassDefFoundError, "failure is contained at the adapter boundary");
            }
            helper.assertValueEqual(port(f, f.source, NORTH).tanks(), 1, "the healthy endpoint still opens");
        });
    }

    @GameTest(template = "line_test")
    public static void providerCommitLinkageFailureStopsOnlyTheAffectedLine(GameTestHelper helper) {
        withMekanism(helper, f -> {
            expose(f.source, NORTH, List.of(tank(null)));
            expose(f.target, NORTH, List.of(tank(() -> { throw new NoClassDefFoundError("test optional dependency after write"); })));
            var from = port(f, f.source, NORTH);
            var failed = port(f, f.target, NORTH);
            from.insert(0, new ChemicalStack(OXYGEN, 2500), false);

            var affected = f.owned.active();
            f.bindMedia(affected, CHEMICAL);
            f.start(affected);
            turn(f);
            helper.assertTrue(!affected.running && !affected.desiredRunning, "uncertain commit must stop this line");
            helper.assertValueEqual(affected.dag.edge(0).lost, 2500, "the whole uncertain extraction is charged");
            helper.assertValueEqual(affected.dag.edge(0).telemetryFaultNode, 1, "the broken target is isolated");
            helper.assertValueEqual(from.contents(0).amount(), 0L, "no speculative refund");
            helper.assertValueEqual(failed.contents(0).amount(), 2500L, "the provider mutated once before throwing");

            var otherTarget = f.anchor.east();
            f.level.setBlockAndUpdate(otherTarget, Blocks.BARREL.defaultBlockState());
            try {
                expose(otherTarget, NORTH, List.of(tank(null)));
                helper.assertTrue(f.owned.create(), "a second canvas can use healthy endpoints");
                var healthy = f.owned.active();
                add(f, healthy, f.source, NORTH);
                add(f, healthy, otherTarget, NORTH);
                helper.assertValueEqual(FactoryControllerGameTests.connect(f.owner, healthy, 0, 1, CHEMICAL, NORTH, NORTH)
                        .diagnostic(), "ok", "connect the healthy provider");
                helper.assertValueEqual(from.insert(0, new ChemicalStack(OXYGEN, 1500), false).amount(), 0L,
                        "new stock for the healthy line");
                f.start(healthy);
                turn(f);
                helper.assertTrue(healthy.running && !affected.running, "the bridge remains usable for other lines");
                helper.assertValueEqual(port(f, otherTarget, NORTH).contents(0).amount(), 1500L, "healthy provider delivered normally");
                helper.assertValueEqual(failed.contents(0).amount(), 2500L, "the failed commit was never retried");
            } finally {
                PORTS.remove(otherTarget);
                f.level.removeBlock(otherTarget, false);
            }
        });
    }

    private static void withMekanism(GameTestHelper helper, Consumer<FactoryControllerGameTests.Fixture> test) {
        helper.assertTrue(ModList.get().isLoaded("mekanism"), "this suite requires the real Mekanism JAR");
        try (var f = new FactoryControllerGameTests.Fixture(helper)) {
            try {
                test.accept(f);
            } finally {
                PORTS.remove(f.source);
                PORTS.remove(f.target);
            }
        }
        helper.succeed();
    }

    private static void add(FactoryControllerGameTests.Fixture f, LiveLineData.Line line, BlockPos pos, Direction face) {
        f.helper.assertValueEqual(FactoryControllerGameTests.add(f.owner, line, pos, face, CHEMICAL),
                "ok", "bind the selected chemical face");
    }

    private static ChemicalPort port(FactoryControllerGameTests.Fixture f, BlockPos pos, Direction face) {
        return Objects.requireNonNull(ChemicalCapabilities.block(f.level, pos, face), "missing real chemical capability");
    }

    private static ChemicalTransfer.Result move(ChemicalPort from, ChemicalPort to) {
        return ChemicalTransfer.step(from, () -> to, 1000, sample -> true, new ChemicalTransfer.Cursor(),
                ThresholdRule.NONE, source -> {});
    }

    private static void turn(FactoryControllerGameTests.Fixture f) {
        FactoryScheduler.runInterval(f.level.getServer(), List.of(f.owner));
    }

    private static void expose(BlockPos pos, Direction face, List<Object> tanks) {
        var proxy = proxy(dynamic(requested -> {
            if (requested != face) throw new AssertionError("unexpected scope: " + requested);
            return tanks;
        }), face);
        PORTS.put(pos, requested -> requested == face ? proxy : null);
    }

    @SuppressWarnings("unchecked")
    private static BlockCapability<Object, Direction> nativeCapability() {
        try {
            var chemical = type("common.capabilities.Capabilities").getField("CHEMICAL").get(null);
            return (BlockCapability<Object, Direction>) chemical.getClass().getMethod("block").invoke(chemical);
        } catch (ReflectiveOperationException incompatible) {
            throw new AssertionError(incompatible);
        }
    }

    private static Object proxy(Object sided, Direction face) {
        try {
            return type("common.capabilities.proxy.ProxyChemicalHandler").getConstructor(type("api.chemical.ISidedChemicalHandler"),
                    Direction.class, type("common.capabilities.holder.IHolder")).newInstance(sided, face, null);
        } catch (ReflectiveOperationException incompatible) {
            throw new AssertionError(incompatible);
        }
    }

    private static Object dynamic(Function<Direction, List<Object>> tanks) {
        try {
            Predicate<Direction> enabled = face -> true;
            return type("common.capabilities.chemical.DynamicChemicalHandler")
                    .getConstructor(Function.class, Predicate.class, Predicate.class, type("api.IContentsListener"))
                    .newInstance(tanks, enabled, enabled, listener(null));
        } catch (ReflectiveOperationException incompatible) {
            throw new AssertionError(incompatible);
        }
    }

    private static Object tank(Runnable onChange) {
        try {
            return type("api.chemical.BasicChemicalTank").getMethod("create", long.class, type("api.IContentsListener"))
                    .invoke(null, 5000L, listener(onChange));
        } catch (ReflectiveOperationException incompatible) {
            throw new AssertionError(incompatible);
        }
    }

    private static Object listener(Runnable action) {
        var listener = type("api.IContentsListener");
        return Proxy.newProxyInstance(listener.getClassLoader(), new Class<?>[]{listener}, (proxy, method, args) -> {
            if (!method.getName().equals("onContentsChanged")) throw new AssertionError(method);
            if (action != null) action.run();
            return null;
        });
    }

    private static Class<?> type(String partial) {
        try {
            return Class.forName("mekanism." + partial);
        } catch (ClassNotFoundException absent) {
            throw new AssertionError(absent);
        }
    }
}
