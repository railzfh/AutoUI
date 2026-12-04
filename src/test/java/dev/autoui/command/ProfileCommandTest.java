package dev.autoui.command;

import com.mojang.brigadier.CommandDispatcher;
import dev.autoui.logistics.FactoryProfiles.EdgeView;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ProfileCommandTest {
    @Test
    void governorReportSeparatesExhaustionFromSlowCallsAndAttributesTheOriginalCaller() {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var gov = new dev.autoui.logistics.WorkBudgetGovernor(dev.autoui.logistics.WorkBudgetGovernor.Limits.DEFAULT, clock::get);
        var line = new dev.autoui.logistics.WorkBudgetGovernor.Context(java.util.UUID.randomUUID(), "minecraft:overworld", "line-2");
        var port = new dev.autoui.logistics.WorkBudgetGovernor.Endpoint(line.dimension(),
                new net.minecraft.core.BlockPos(-3, 64, 17).asLong(), 2, "FLUID");
        gov.beginTick(17);
        try (var work = gov.work(line)) {
            assertTrue(work.probe(1));
            var start = clock.get();
            clock.addAndGet(2_000_000);
            work.recordEndpointCall(port, start, false);
            assertFalse(work.probe(1), "elapsed allowance can exhaust before unit allowance");
        }
        var view = gov.snapshot(line);
        var report = BudgetReport.usage(view);
        assertTrue(report.contains("probe=1/2048") && report.contains("deferred=1") && report.contains("tick=17"), report);
        assertEquals(1, view.current().probe().denied());
        var row = gov.slowEndpoints().get(port);
        assertEquals(line, row.lastContext());
        var message = BudgetReport.endpoint(port, row, 17);
        assertTrue(message.contains("-3, 64, 17") && message.contains("north/FLUID")
                && message.contains("2000.00 us") && message.contains("retry"), message);
    }

    @Test
    void commandTreeRequiresLevelTwoForTheWholeSubtree() {
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        ProfileCommand.register(dispatcher);
        var profile = dispatcher.getRoot().getChild("autoui").getChild("profile");
        var source = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null, 1, "test",
                Component.literal("test"), null, null);
        assertFalse(profile.canUse(source));
        assertTrue(profile.canUse(source.withPermission(2)));
    }

    @Test
    void formatterDistinguishesUnmeasuredFromMeasuredSubmicrosecondWork() {
        assertTrue(ProfileCommand.describe(new EdgeView(1, "ITEM", 2, 3, 1, -1, null, null))
                .contains("last attempt=not sampled"));
        assertTrue(ProfileCommand.describe(new EdgeView(1, "ITEM", 2, 3, 1, 500, null, "rejected"))
                .contains("last attempt=0.50 us"));
        assertTrue(ProfileCommand.describe(new EdgeView(1, "ITEM", 2, 3, 1, 500, null, "rejected"))
                .contains("result=rejected"));
    }
}
