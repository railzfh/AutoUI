package dev.autoui.logistics;

import net.minecraft.server.MinecraftServer;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

public class FtbTeamsAccessTest {
    private static final UUID OWNER = new UUID(2, 1), MEMBER = new UUID(2, 2), INVITE = new UUID(2, 3),
            ALLY = new UUID(2, 4);

    @Test
    void publicApiReadsCurrentPartyMembershipButNeverInvitesOrAllies() throws ReflectiveOperationException {
        var bridge = FtbTeamsAccess.Bridge.link(Entry.class, Api.class, Manager.class, Team.class, Rank.class);
        var team = new Party(true, true, Map.of(OWNER, Rank.OWNER, MEMBER, Rank.MEMBER, INVITE, Rank.INVITED, ALLY, Rank.ALLY));
        Entry.state = new State(true, player -> player.equals(OWNER) ? Optional.of(team) : Optional.empty());

        assertTrue(bridge.sameParty(null, OWNER, MEMBER));
        assertFalse(bridge.sameParty(null, OWNER, INVITE));
        assertFalse(bridge.sameParty(null, OWNER, ALLY));
        assertFalse(bridge.sameParty(null, MEMBER, OWNER));

        Entry.state = new State(true, player -> player.equals(OWNER)
                ? Optional.of(new Party(false, true, team.ranks())) : Optional.empty());
        assertFalse(bridge.sameParty(null, OWNER, MEMBER));
        Entry.state = new State(false, player -> { throw new AssertionError("manager is not loaded"); });
        assertFalse(bridge.sameParty(null, OWNER, MEMBER));
    }

    @Test
    void missingOrIncompatibleIntegrationNeverGrantsMembership() {
        assertFalse(FtbTeamsAccess.sameParty(null, OWNER, MEMBER));
        assertThrows(NoSuchMethodException.class,
                () -> FtbTeamsAccess.Bridge.link(Entry.class, Api.class, Manager.class, Team.class, Object.class));
    }

    public static final class Entry {
        private static Api state;
        public static Api api() { return state; }
    }

    public interface Api {
        boolean isManagerLoaded();
        Manager getManager();
    }

    public interface Manager {
        default MinecraftServer getServer() { return null; }
        Optional<Team> getTeamForPlayerID(UUID player);
    }

    public interface Team {
        boolean isPartyTeam();
        boolean isValid();
        Rank getRankForPlayer(UUID player);
    }

    public enum Rank {
        NONE, ALLY, INVITED, MEMBER, OFFICER, OWNER;
        public boolean isMemberOrBetter() { return ordinal() >= MEMBER.ordinal(); }
    }

    private record State(boolean isManagerLoaded, Manager getManager) implements Api {}

    private record Party(boolean isPartyTeam, boolean isValid, Map<UUID, Rank> ranks) implements Team {
        @Override public Rank getRankForPlayer(UUID player) { return ranks.getOrDefault(player, Rank.NONE); }
    }
}
