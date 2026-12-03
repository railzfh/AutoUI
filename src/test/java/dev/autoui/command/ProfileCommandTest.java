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
