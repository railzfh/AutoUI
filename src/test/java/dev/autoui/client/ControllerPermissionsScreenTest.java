package dev.autoui.client;

import org.junit.jupiter.api.Test;

import static dev.autoui.logistics.ControllerRole.*;
import static org.junit.jupiter.api.Assertions.*;

class ControllerPermissionsScreenTest {
    @Test
    void acceptsOnlineNamesAndOfflineUuidsWithoutReinterpretingPartialUuids() {
        var uuid = "89a47150-579e-4f69-87af-7c2b21ae070a";

        assertEquals("Alice_2", ControllerPermissionsScreen.subject(" Alice_2 "));
        assertEquals(uuid, ControllerPermissionsScreen.subject(uuid.toUpperCase(java.util.Locale.ROOT)));
        assertNull(ControllerPermissionsScreen.subject("a-b-c-d-e"));
        assertNull(ControllerPermissionsScreen.subject("Alice Smith"));
        assertNull(ControllerPermissionsScreen.subject("abcdefghijklmnopq"));
    }

    @Test
    void unavailableTeamsCanOnlyClearAnExistingTeamPolicy() {
        assertFalse(ControllerPermissionsScreen.canSetTeam(VIEWER, DENIED, false));
        assertTrue(ControllerPermissionsScreen.canSetTeam(DENIED, COLLABORATOR, false));
        assertTrue(ControllerPermissionsScreen.canSetTeam(COLLABORATOR, VIEWER, true));
        assertFalse(ControllerPermissionsScreen.canSetTeam(VIEWER, VIEWER, true));
        assertFalse(ControllerPermissionsScreen.canSetTeam(OWNER, VIEWER, true));
    }

    @Test
    void vanillaMinimumGuiSizeKeepsTheGrantListAboveItsForm() {
        var layout = ControllerPermissionsScreen.layout(320, 240);

        assertTrue(layout.rows() >= 2);
        assertTrue(layout.rowY(layout.rows() - 1) + 18 <= layout.formY());
        assertTrue(layout.footerY() + 20 <= 240);
        assertTrue(layout.left() >= 8 && layout.right() <= 312);
    }
}
