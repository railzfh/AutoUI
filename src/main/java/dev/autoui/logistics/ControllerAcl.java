package dev.autoui.logistics;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Persisted grants only. Ownership is sourced separately from the physical host. */
public final class ControllerAcl {
    public static final int MAX_GRANTS = 64;
    public static final ControllerAcl EMPTY = new ControllerAcl(Map.of(), ControllerRole.DENIED);

    private final Map<UUID, ControllerRole> explicitRoles;
    private final ControllerRole teamRole;
    private final UUID revision = UUID.randomUUID();

    private ControllerAcl(Map<UUID, ControllerRole> explicitRoles, ControllerRole teamRole) {
        this.explicitRoles = Map.copyOf(explicitRoles);
        this.teamRole = teamRole;
    }

    public Map<UUID, ControllerRole> explicitRoles() { return explicitRoles; }
    public ControllerRole teamRole() { return teamRole; }
    public UUID revision() { return revision; }

    ControllerRole role(UUID ownerId, UUID actorId, boolean remoteOperator, BooleanSupplier sameParty) {
        if (ownerId == null || actorId == null) return ControllerRole.DENIED;
        if (ownerId.equals(actorId)) return ControllerRole.OWNER;
        var explicit = explicitRoles.get(actorId);
        if (explicit != null) return explicit;
        if (teamRole.assignable() && sameParty.getAsBoolean()) return teamRole;
        return remoteOperator ? ControllerRole.VIEWER : ControllerRole.DENIED;
    }

    ControllerAcl withExplicit(UUID subject, ControllerRole role) {
        if (subject == null || role == null || !role.assignable()) return null;
        var previous = explicitRoles.get(subject);
        if (previous == role) return this;
        if (previous == null && explicitRoles.size() >= MAX_GRANTS) return null;
        var next = new HashMap<>(explicitRoles);
        next.put(subject, role);
        return new ControllerAcl(next, teamRole);
    }

    ControllerAcl withoutExplicit(UUID subject) {
        if (subject == null || !explicitRoles.containsKey(subject)) return this;
        var next = new HashMap<>(explicitRoles);
        next.remove(subject);
        return new ControllerAcl(next, teamRole);
    }

    ControllerAcl withTeamRole(ControllerRole role) {
        if (role == null || role == ControllerRole.OWNER) return null;
        return role == teamRole ? this : new ControllerAcl(explicitRoles, role);
    }

    public static ControllerAcl read(CompoundTag tag) {
        var team = readRole(tag.getString("team_role"));
        var saved = tag.getList("grants", Tag.TAG_COMPOUND);
        var explicit = new HashMap<UUID, ControllerRole>();
        for (int i = 0; i < Math.min(MAX_GRANTS, saved.size()); i++) {
            var grant = saved.getCompound(i);
            var role = readRole(grant.getString("role"));
            if (role.assignable() && grant.hasUUID("subject")) explicit.putIfAbsent(grant.getUUID("subject"), role);
        }
        return explicit.isEmpty() && team == ControllerRole.DENIED ? EMPTY : new ControllerAcl(explicit, team);
    }

    public CompoundTag save() {
        var result = new CompoundTag();
        if (teamRole.assignable()) result.putString("team_role", writeRole(teamRole));
        if (!explicitRoles.isEmpty()) {
            var grants = new ListTag();
            explicitRoles.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                var grant = new CompoundTag();
                grant.putUUID("subject", entry.getKey());
                grant.putString("role", writeRole(entry.getValue()));
                grants.add(grant);
            });
            result.put("grants", grants);
        }
        return result;
    }

    private static ControllerRole readRole(String name) {
        return switch (name) {
            case "viewer" -> ControllerRole.VIEWER;
            case "collaborator" -> ControllerRole.COLLABORATOR;
            default -> ControllerRole.DENIED;
        };
    }

    private static String writeRole(ControllerRole role) {
        return role == ControllerRole.VIEWER ? "viewer" : "collaborator";
    }
}
