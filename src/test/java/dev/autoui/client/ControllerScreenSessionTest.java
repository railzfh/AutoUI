package dev.autoui.client;

import dev.autoui.logistics.HostToken;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static dev.autoui.logistics.ControllerRole.*;
import static org.junit.jupiter.api.Assertions.*;

class ControllerScreenSessionTest {
    private static final ResourceLocation WORLD = ResourceLocation.parse("minecraft:overworld");
    private static final HostToken OPEN = token(1, 10);

    @Test
    void viewerCanReadButNeverInheritsWriteOrManageFromTheScreen() {
        var session = new ControllerScreenSession(OPEN);

        var viewer = session.role(true, OPEN, OPEN, VIEWER);
        assertTrue(viewer.canRead());
        assertFalse(viewer.canWrite());
        assertFalse(viewer.canManage());
        assertTrue(session.role(true, OPEN, OPEN, COLLABORATOR).canWrite());
        assertFalse(session.role(true, OPEN, OPEN, COLLABORATOR).canManage());
        assertTrue(session.role(true, OPEN, OPEN, OWNER).canManage());
        assertFalse(session.role(true, OPEN, OPEN, VIEWER).canWrite(), "role changes apply without reopening");
    }

    @Test
    void hiddenScreenCannotActEvenWithAnOwnerView() {
        var session = new ControllerScreenSession(OPEN);

        assertSame(DENIED, session.role(false, OPEN, OPEN, OWNER));
        assertSame(OWNER, session.role(true, token(1, 10), OPEN, OWNER));
    }

    @Test
    void oldScreenRejectsAnotherControllerAndANewSessionOfTheSameController() {
        var session = new ControllerScreenSession(OPEN);
        var otherController = token(2, 10);
        var reopened = token(1, 11);

        assertSame(DENIED, session.role(true, otherController, otherController, OWNER));
        assertSame(DENIED, session.role(true, reopened, reopened, OWNER));
        assertSame(DENIED, session.role(true, OPEN, reopened, OWNER), "a role and token must describe the same open");
        assertSame(DENIED, session.role(true, null, OPEN, OWNER), "disconnect revokes the displayed role");
        assertSame(DENIED, session.role(true, OPEN, null, DENIED), "a missing descriptor only permits polling");
        assertTrue(session.active(OPEN));
    }

    @Test
    void closingInvalidatesTheCapturedTokenEvenBeforeTheServerReopens() {
        var session = new ControllerScreenSession(OPEN);
        session.close();

        assertFalse(session.active(OPEN));
        assertSame(DENIED, session.role(true, OPEN, OPEN, OWNER));
        assertSame(OWNER, new ControllerScreenSession(token(1, 11)).role(true, token(1, 11), token(1, 11), OWNER));
    }

    private static HostToken token(int host, int open) {
        return new HostToken(new UUID(0, host), new UUID(0, open), WORLD);
    }
}
