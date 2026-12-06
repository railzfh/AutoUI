package dev.autoui.client;

import dev.autoui.logistics.ControllerUpgradeNetwork.Power;
import dev.autoui.logistics.ControllerUpgradeNetwork.Range;
import dev.autoui.logistics.ControllerUpgradeNetwork.Request;
import dev.autoui.logistics.ControllerUpgradeNetwork.Summary;
import dev.autoui.logistics.ControllerUpgradeNetwork.Track;
import dev.autoui.logistics.ControllerUpgradeNetwork.View;
import dev.autoui.logistics.ControllerRole;
import dev.autoui.logistics.HostToken;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.UUID;

import static dev.autoui.logistics.ControllerRole.*;
import static dev.autoui.logistics.ControllerUpgrades.Action.*;
import static org.junit.jupiter.api.Assertions.*;

class ControllerUpgradesScreenTest {
    private final HostToken token = new HostToken(UUID.randomUUID(), UUID.randomUUID(), ResourceLocation.withDefaultNamespace("overworld"));
    private final UUID request = UUID.randomUUID();

    @Test
    void actualActionCallbackTargetsTheDisplayedRevisionAndRejectsStaleOrViewerButtons() {
        var sent = new ArrayList<Request>();
        var owner = view(OWNER, 9, 14);
        var fresh = view(OWNER, 10, 14);
        var viewer = view(VIEWER, 9, 14);
        assertTrue(ControllerUpgradesScreen.submit(owner, owner, token, request, UPGRADE_SPEED, sent::add));
        assertEquals(new Request(token, request, 9, 7, UPGRADE_SPEED), sent.getFirst());
        assertFalse(ControllerUpgradesScreen.submit(owner, fresh, token, request, UPGRADE_SPEED, sent::add));
        assertFalse(ControllerUpgradesScreen.submit(viewer, viewer, token, request, INSTALL_T2, sent::add));
        var otherSession = new HostToken(token.hostId(), UUID.randomUUID(), token.dimension());
        assertFalse(ControllerUpgradesScreen.submit(owner, owner, otherSession, request, INSTALL_T2, sent::add));
        assertEquals(1, sent.size());
    }

    @Test
    void actionCallbackCannotSpendMissingChipsOrInstallTheSameCard() {
        var sent = new ArrayList<Request>();
        var shortfall = view(COLLABORATOR, 2, 3);
        assertEquals(3, shortfall.summary().speed().shortfall(shortfall.summary().chips()));
        assertFalse(ControllerUpgradesScreen.submit(shortfall, shortfall, token, request, UPGRADE_SPEED, sent::add));
        assertFalse(ControllerUpgradesScreen.submit(shortfall, shortfall, token, request, UPGRADE_ARRAY, sent::add));
        assertFalse(ControllerUpgradesScreen.submit(shortfall, shortfall, token, request, INSTALL_T1, sent::add));
        assertTrue(ControllerUpgradesScreen.submit(shortfall, shortfall, token, request, INSTALL_T2, sent::add));
        assertTrue(ControllerUpgradesScreen.submit(shortfall, shortfall, token, request, REMOVE_CARD, sent::add));
        assertEquals(2, sent.size());
    }

    @Test
    void narrowAndWideLayoutsKeepTrackTextAndActionControlsApart() {
        for (int width : new int[] {320, 854}) {
            var layout = ControllerUpgradesScreen.layout(width, 240);
            assertTrue(layout.left() >= 8 && layout.right() <= width - 8);
            assertTrue(layout.top() >= 4 && layout.top() + layout.height() <= 236);
            assertTrue(layout.trackTextEnd() <= layout.trackActionX() - 4);
            assertTrue(layout.trackY(2) + 25 < layout.rangeY());
            assertTrue(layout.installX(1) + layout.rangeButtonWidth() < layout.installX(2));
            assertTrue(layout.installX(2) + layout.rangeButtonWidth() < layout.returnX());
            assertTrue(layout.returnX() + layout.rangeButtonWidth() <= layout.right());
        }
    }

    @Test
    void viewersSeeAnInspectionLabelWithoutChangingTheGraphEntryPoint() {
        assertEquals("autoui.dag.view_entry", ((TranslatableContents) LiveLineScreen.graphEntry(VIEWER).getContents()).getKey());
        assertEquals("autoui.dag.entry", ((TranslatableContents) LiveLineScreen.graphEntry(COLLABORATOR).getContents()).getKey());
    }

    private View view(ControllerRole role, long revision, int chips) {
        return new View(token, UUID.randomUUID(), role, null,
                new Summary(revision, 7, new Track(0, 20, 15, 6), new Track(1, 2, 4, 4), new Track(3, 64, 0, 0),
                        new Range(1, 16, 32, 64, true, true), chips, new Power(false, 0, 0)));
    }
}
