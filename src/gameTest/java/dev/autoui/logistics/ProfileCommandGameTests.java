package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.FactoryControllerGameTests.Fixture;
import dev.autoui.logistics.dag.DagGraph;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.stream.IntStream;

import static dev.autoui.logistics.dag.MediaType.ITEM;
import static dev.autoui.logistics.registry.RelativeFace.FRONT;
@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ProfileCommandGameTests {
    @GameTest(template = "line_test")
    public static void largeLineProfilePagesStoredEdgesWithoutDumpingTheWholeGraph(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            int face = FRONT.code();
            var nodes = IntStream.range(0, 110).boxed().toList();
            var edges = IntStream.range(0, 1000)
                    .mapToObj(id -> new DagGraph.Edge(id, id / 100, 10 + id % 100, List.of(), true,
                            DagGraph.NO_RELAY, ITEM, face, face)).toList();
            var ports = nodes.stream().map(node -> new DagGraph.Port(node, ITEM, face)).toList();
            var devices = new HashMap<Integer, DagLineState.Device>();
            var barrel = BuiltInRegistries.BLOCK.getKey(Blocks.BARREL);
            for (int node : nodes) {
                var pos = f.anchor.offset(node % 11 - 5, 3 + node / 11, 1);
                devices.put(node, new DagLineState.Device(pos, barrel, Direction.NORTH, Direction.NORTH));
            }
            line.installGraph(new DagLineState(new DagGraph(nodes, edges, ports), devices));
            var id = "\"" + f.level.dimension().location() + "/" + f.hostId + "/" + line.id + "\"";
            var output = new Output();
            var operator = f.level.getServer().createCommandSourceStack().withLevel(f.level).withSource(output).withPermission(2);
            String first = command(operator, output, "line " + id);
            String last = command(operator, output, "line " + id + " 20");
            helper.assertTrue(first.contains("page 1/20") && last.contains("page 20/20"), "report names the selected page");
            helper.assertValueEqual(first.lines().filter(s -> s.startsWith("edge=")).count(), 50L, "bounded first page");
            helper.assertValueEqual(last.lines().filter(s -> s.startsWith("edge=")).count(), 50L, "bounded last page");
            helper.assertTrue(!first.equals(last) && line.dag.graph.edges().size() == 1000, "paging only changes the read view");
            helper.succeed();
        }
    }

    @GameTest(template = "line_test")
    public static void installedCommandChecksPermissionReportsRealSamplesAndResetsOnlyTiming(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var line = f.owned.active();
            f.bindItems(line, f.source, f.target);
            f.start(line);
            var source = (BaseContainerBlockEntity) f.level.getBlockEntity(f.source);
            var target = (BaseContainerBlockEntity) f.level.getBlockEntity(f.target);
            source.setItem(0, ItemStack.EMPTY);
            var server = f.level.getServer();
            for (int i = 0; i < 40 && line.dag.backoffMultiplier(0) != 8; i++) {
                FactoryScheduler.runInterval(server);
            }
            helper.assertValueEqual(line.dag.backoffMultiplier(0), 8, "precondition: source inventory completed its scans");

            var output = new Output();
            var operator = server.createCommandSourceStack().withLevel(f.level).withSource(output).withPermission(2);
            var timing = line.timingSnapshot();
            helper.assertTrue(timing.samples() > 0 && timing.avgMicros() > 0, "real scheduler produced samples");
            var denied = command(operator.withPermission(1), output, "reset");
            helper.assertTrue(!denied.isBlank() && !denied.contains("Reset AutoUI timing"),
                    "level one cannot execute the profile subtree: " + denied);
            helper.assertValueEqual(line.timingSnapshot(), timing, "denied reset does not alter samples");

            var overview = command(operator, output, "");
            helper.assertTrue(overview.contains("online owner") && overview.contains("running") && overview.contains("paused") && overview.contains("backoff edges")
                    && overview.contains("us/tick") && overview.contains("50000 us/tick") && overview.contains("Top 5"),
                    "overview reports live counts, measured dispatch cost and the tick denominator: " + overview);
            var top = command(operator, output, "top 1");
            helper.assertTrue(top.contains("avg") && top.contains("peak") && top.contains("anchor=")
                    && top.contains("active edges=") && top.contains("bottleneck=")
                    && top.contains("owner=") && top.contains("minecraft:overworld"), "top reports cost and location: " + top);

            var secondAnchor = f.anchor.above(2);
            var secondHost = FactoryControllerGameTests.place(f.level, secondAnchor, f.owner);
            try {
                var unqualified = command(operator, output, "line " + line.id);
                helper.assertTrue(unqualified.contains("Ambiguous") && unqualified.contains("controllerId"),
                        "duplicate line IDs from one owner are disambiguated by controller: " + unqualified);
                var otherKey = f.level.dimension().location() + "/" + secondHost.controllerId() + "/" + line.id;
                helper.assertTrue(command(operator, output, "line \"" + otherKey + "\"").contains(otherKey),
                        "the second host can be addressed even when the bounded suggestions list omits it");
            } finally {
                f.level.removeBlock(secondAnchor, false);
            }
            var key = f.level.dimension().location() + "/" + f.hostId + "/" + line.id;
            var detail = command(operator, output, "line \"" + key + "\"");
            helper.assertTrue(detail.contains("STARVED") && detail.contains("edge=0") && detail.contains("root=edge 0 node 0")
                    && detail.contains("8x") && !detail.contains("last attempt=not sampled") && detail.contains("last attempt="),
                    "qualified details expose the actual idle root, last attempt cost and backoff tier: " + detail);

            String revision = line.graphRevision.toString();
            source.setItem(0, new ItemStack(Items.IRON_INGOT, 2));
            helper.assertTrue(command(operator, output, "reset").contains("timing"), "operator reset acknowledges the samples");
            helper.assertFalse(line.timingSnapshot().sampled(), "reset clears real timing samples");
            helper.assertTrue(command(operator, output, "line \"" + key + "\"").contains("last attempt=not sampled"),
                    "reset clears edge timing as well");
            helper.assertTrue(line.running && line.graphRevision.toString().equals(revision), "reset preserves runtime and graph");
            helper.assertValueEqual(List.of(source.countItem(Items.IRON_INGOT), target.countItem(Items.IRON_INGOT)),
                    List.of(2, 0), "command does not move or discard any stock");
            FactoryScheduler.runInterval(server);
            helper.assertValueEqual(target.countItem(Items.IRON_INGOT), 0, "reset does not wake the resting edge");
            LiveLineData.forget(f.level);
            try {
                helper.assertTrue(command(operator, output, "line \"" + key + "\"").contains("Unknown"),
                        "a diagnostics query cannot open a dormant table to resolve an ID");
                command(operator, output, "reset");
                helper.assertTrue(LiveLineData.existing(f.level) == null, "reset must not reopen a dormant table");
            } finally {
                LiveLineData.get(f.level);
            }
            helper.succeed();
        }
    }

    private static String command(CommandSourceStack source, Output output, String tail) {
        output.lines.clear();
        source.getServer().getCommands().performPrefixedCommand(source, "autoui profile" + (tail.isEmpty() ? "" : " " + tail));
        return String.join("\n", output.lines);
    }

    private static final class Output implements CommandSource {
        final List<String> lines = new ArrayList<>();
        @Override public void sendSystemMessage(Component message) { lines.add(message.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}
