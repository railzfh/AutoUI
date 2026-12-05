package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccessGameTests.Actor;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static dev.autoui.logistics.ControllerAccessGameTests.place;

@GameTestHolder(AutoUi.ID)
@PrefixGameTestTemplate(false)
public final class ControllerCommandGameTests {
    @GameTest(template = "line_test")
    public static void operatorCommandReadsAcrossLoadedDimensionsAndDoesNotFollowReplacement(GameTestHelper helper) {
        var level = helper.getLevel();
        var nether = Objects.requireNonNull(level.getServer().getLevel(Level.NETHER));
        var owner = new Actor(level);
        var guest = new Actor(nether);
        var pos = helper.absolutePos(new BlockPos(3, 1, 3));
        place(level, pos, owner);
        var output = new Output();
        var commands = level.getServer().getCommands();
        var dimension = level.dimension().location().toString();
        var open = "autoui controller open " + pos.getX() + " " + pos.getY() + " " + pos.getZ() + " " + dimension;
        try {
            commands.performPrefixedCommand(guest.createCommandSourceStack().withPermission(2).withSource(output), open);
            helper.assertValueEqual(ControllerAccess.activeGraph(guest).role(), ControllerRole.DENIED,
                    "command source permission alone cannot promote a non-OP actor");

            guest.permission = 2;
            var source = guest.createCommandSourceStack().withSource(output);
            commands.performPrefixedCommand(source, open);
            var graph = ControllerAccess.activeGraph(guest);
            helper.assertValueEqual(graph.role(), ControllerRole.VIEWER, "remote OP opens a read-only console");
            helper.assertTrue(graph.scope().level() == level && guest.serverLevel() == nether,
                    "scope resolves the host's world, not the actor's");
            helper.assertTrue(ControllerAccess.writableGraph(guest).scope() == null
                    && ControllerAccess.grant(guest, graph.hostId(), guest.getUUID(), ControllerRole.COLLABORATOR)
                            == ControllerAccess.AclResult.DENIED,
                    "command cannot authorize writing or grant more access");
            helper.assertValueEqual(FactoryController.loaded(level, pos).ownerId(), owner.getUUID(), "OP never claims the host");
            helper.assertTrue(output.messages.stream().anyMatch(message -> message.getString().contains(owner.getUUID().toString())
                            && message.getString().contains(pos.toShortString())),
                    "open acknowledgement contains the resolved owner fallback and destination coordinates");

            output.messages.clear();
            commands.performPrefixedCommand(source, "autoui controller list " + dimension);
            helper.assertTrue(output.messages.size() <= 12 && output.messages.getFirst().getString().contains(dimension),
                    "bounded list identifies the paged dimension");

            var unloaded = new BlockPos(21_000_000, 70, 21_000_000);
            commands.performPrefixedCommand(source, "autoui controller open 21000000 70 21000000 " + dimension);
            helper.assertFalse(level.hasChunkAt(unloaded), "opening another coordinate did not load a chunk");

            helper.assertTrue(ControllerAccess.openLocal(owner, level, pos), "owner can change the remote operator's role");
            helper.assertValueEqual(ControllerAccess.grant(owner, graph.hostId(), guest.getUUID(), ControllerRole.COLLABORATOR),
                    ControllerAccess.AclResult.APPLIED, "an existing remote session can gain an explicit grant");
            var writable = ControllerAccess.writableGraph(guest);
            helper.assertValueEqual(writable.role(), ControllerRole.COLLABORATOR, "explicit collaborators may remotely edit settings");
            for (var op : List.of(DagNetwork.Op.ADD_NODE, DagNetwork.Op.ADD_MEMBER)) {
                try {
                    DagGraphEditing.edit(writable.scope(), guest, writable.line().dag,
                            new DagNetwork.Request(writable.line().id, op, 0, -1, MediaType.ITEM, -1, -1),
                            writable.line().profile);
                    helper.fail("aimed " + op + " ignored the actor's dimension");
                } catch (DagGraphEditing.Refused refused) {
                    helper.assertValueEqual(refused.getMessage(), "denied", "never map a raycast from a different world");
                }
            }

            level.removeBlock(pos, false);
            place(level, pos, owner);
            helper.assertFalse(graph.hostId().equals(FactoryController.loaded(level, pos).controllerId()),
                    "new placement at the exact same position has a different identity");
            helper.assertValueEqual(ControllerAccess.activeGraph(guest).role(), ControllerRole.DENIED,
                    "a stale remote session cannot follow the replacement");
            helper.succeed();
        } finally {
            level.removeBlock(pos, false);
        }
    }

    @GameTest(template = "line_test")
    public static void controllerListBoundsEachPageAndLinksItsCoordinates(GameTestHelper helper) {
        var level = helper.getLevel();
        var owner = new Actor(level);
        var base = helper.absolutePos(new BlockPos(3, 30, 3));
        var controllers = new ArrayList<BlockPos>();
        var output = new Output();
        var source = level.getServer().createCommandSourceStack().withLevel(level).withSource(output).withPermission(2);
        var list = "autoui controller list " + level.dimension().location();
        try {
            for (int y = 0; y < 12; y++) {
                var pos = base.above(y);
                place(level, pos, owner);
                controllers.add(pos);
            }
            source.getServer().getCommands().performPrefixedCommand(source, list);
            var first = output.links();
            helper.assertValueEqual(first.size(), 10, "first page caps listed controllers");
            for (var link : first) {
                helper.assertTrue(link.getAction() == ClickEvent.Action.RUN_COMMAND
                                && link.getValue().startsWith("/autoui controller open ") && link.getValue().endsWith(" " + level.dimension().location()),
                        "a controller's coordinates open its dimension and position");
            }
            output.messages.clear();
            source.getServer().getCommands().performPrefixedCommand(source, list + " 2");
            var next = output.links();
            helper.assertTrue(next.size() >= 2 && next.size() <= 10 && next.stream().noneMatch(first::contains),
                    "second page reports a different slice without listing the whole dimension");
            helper.succeed();
        } finally {
            controllers.forEach(pos -> level.removeBlock(pos, false));
        }
    }

    private static final class Output implements CommandSource {
        final List<Component> messages = new ArrayList<>();
        @Override public void sendSystemMessage(Component message) { messages.add(message); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }

        List<ClickEvent> links() {
            return messages.stream().filter(message -> message.getContents() instanceof TranslatableContents)
                    .map(message -> (TranslatableContents) message.getContents())
                    .filter(contents -> contents.getKey().equals("autoui.controller.command.row"))
                    .map(contents -> ((Component) contents.getArgs()[1]).getStyle().getClickEvent()).toList();
        }
    }
}
