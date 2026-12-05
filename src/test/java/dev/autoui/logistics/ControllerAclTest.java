package dev.autoui.logistics;

import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static dev.autoui.logistics.ControllerRole.COLLABORATOR;
import static dev.autoui.logistics.ControllerRole.DENIED;
import static dev.autoui.logistics.ControllerRole.OWNER;
import static dev.autoui.logistics.ControllerRole.VIEWER;
import static org.junit.jupiter.api.Assertions.*;

class ControllerAclTest {
    private static final UUID OWNER_ID = new UUID(1, 1);
    private static final UUID OTHER = new UUID(1, 2);

    @Test
    void onlyTheActualOwnerCanManageAndAnUnaffiliatedRemoteOperatorOnlyReads() {
        var acl = ControllerAcl.EMPTY;
        assertEquals(OWNER, acl.role(OWNER_ID, OWNER_ID, false, () -> false));
        assertEquals(DENIED, acl.role(OWNER_ID, OTHER, false, () -> true));
        assertEquals(DENIED, acl.role(null, OTHER, true, () -> true));
        var remote = acl.role(OWNER_ID, OTHER, true, () -> false);
        assertEquals(VIEWER, remote);
        assertTrue(remote.canRead());
        assertFalse(remote.canWrite());
        assertFalse(remote.canManage());
        assertTrue(OWNER.canWrite());
        assertTrue(OWNER.canManage());
    }

    @Test
    void anExplicitViewerStaysReadOnlyEvenWhenTheTeamCanWrite() {
        var acl = ControllerAcl.EMPTY.withTeamRole(COLLABORATOR).withExplicit(OTHER, VIEWER);
        assertEquals(VIEWER, acl.role(OWNER_ID, OTHER, true, () -> {
            throw new AssertionError("an explicit role does not consult the team");
        }));
        acl = acl.withoutExplicit(OTHER);
        assertEquals(COLLABORATOR, acl.role(OWNER_ID, OTHER, false, () -> true));
        assertEquals(DENIED, acl.role(OWNER_ID, OTHER, false, () -> false));
        assertTrue(COLLABORATOR.canWrite());
        assertFalse(COLLABORATOR.canManage());
    }

    @Test
    void persistentGrantsAreBoundedAndCannotEncodeOwnership() {
        var acl = ControllerAcl.EMPTY.withExplicit(OTHER, COLLABORATOR).withTeamRole(VIEWER);
        for (int i = 1; i < ControllerAcl.MAX_GRANTS; i++) {
            acl = acl.withExplicit(new UUID(2, i), VIEWER);
        }
        assertNull(acl.withExplicit(new UUID(3, 1), VIEWER));
        assertNull(acl.withExplicit(OTHER, OWNER));
        assertNull(acl.withTeamRole(OWNER));

        var loaded = ControllerAcl.read(acl.save());
        assertEquals(acl.explicitRoles(), loaded.explicitRoles());
        assertEquals(VIEWER, loaded.teamRole());
        assertEquals(VIEWER, loaded.withExplicit(OTHER, VIEWER).explicitRoles().get(OTHER));
        assertEquals(COLLABORATOR, loaded.explicitRoles().get(OTHER));

        var malformed = new CompoundTag();
        malformed.putString("team_role", "owner");
        assertEquals(DENIED, ControllerAcl.read(malformed).role(OWNER_ID, OTHER, false, () -> true));
    }
}
