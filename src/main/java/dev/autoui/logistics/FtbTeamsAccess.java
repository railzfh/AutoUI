package dev.autoui.logistics;

import com.mojang.logging.LogUtils;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.ModList;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.Optional;
import java.util.UUID;

import static java.lang.invoke.MethodType.methodType;

/** Optional read-only bridge to the public FTB Teams 1.21.1 API (verified against 2101.1.12). */
final class FtbTeamsAccess {
    private static final String API = "dev.ftb.mods.ftbteams.api.";

    private FtbTeamsAccess() {}

    static boolean sameParty(MinecraftServer server, UUID owner, UUID actor) {
        var bridge = installed();
        return bridge != null && bridge.sameParty(server, owner, actor);
    }

    static boolean available(MinecraftServer server) {
        var bridge = installed();
        return bridge != null && bridge.available(server);
    }

    private static Bridge installed() {
        var mods = ModList.get();
        return mods != null && mods.isLoaded("ftbteams") ? OptionalBridge.INSTANCE : null;
    }

    private static final class OptionalBridge {
        private static final Bridge INSTANCE = link();

        private static Bridge link() {
            try {
                return Bridge.link(type("FTBTeamsAPI"), type("FTBTeamsAPI$API"), type("TeamManager"), type("Team"), type("TeamRank"));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                LogUtils.getLogger().warn("AutoUI team grants disabled: incompatible FTB Teams public API ({})", unavailable.toString());
                return null;
            }
        }

        private static Class<?> type(String name) throws ClassNotFoundException {
            return Class.forName(API + name, false, FtbTeamsAccess.class.getClassLoader());
        }
    }

    record Bridge(MethodHandle api, MethodHandle loaded, MethodHandle manager, MethodHandle server,
                  MethodHandle effectiveTeam, MethodHandle party, MethodHandle valid, MethodHandle rank,
                  MethodHandle member) {
        static Bridge link(Class<?> entry, Class<?> api, Class<?> manager, Class<?> team, Class<?> rank)
                throws ReflectiveOperationException {
            var lookup = MethodHandles.publicLookup();
            return new Bridge(
                    lookup.findStatic(entry, "api", methodType(api)).asType(methodType(Object.class)),
                    lookup.findVirtual(api, "isManagerLoaded", methodType(boolean.class)).asType(methodType(boolean.class, Object.class)),
                    lookup.findVirtual(api, "getManager", methodType(manager)).asType(methodType(Object.class, Object.class)),
                    lookup.findVirtual(manager, "getServer", methodType(MinecraftServer.class)).asType(methodType(MinecraftServer.class, Object.class)),
                    lookup.findVirtual(manager, "getTeamForPlayerID", methodType(Optional.class, UUID.class))
                            .asType(methodType(Optional.class, Object.class, UUID.class)),
                    lookup.findVirtual(team, "isPartyTeam", methodType(boolean.class)).asType(methodType(boolean.class, Object.class)),
                    lookup.findVirtual(team, "isValid", methodType(boolean.class)).asType(methodType(boolean.class, Object.class)),
                    lookup.findVirtual(team, "getRankForPlayer", methodType(rank, UUID.class))
                            .asType(methodType(Object.class, Object.class, UUID.class)),
                    lookup.findVirtual(rank, "isMemberOrBetter", methodType(boolean.class)).asType(methodType(boolean.class, Object.class)));
        }

        boolean available(MinecraftServer expectedServer) {
            try {
                return currentManager(expectedServer) != null;
            } catch (Throwable unavailable) {
                return noGrant(unavailable);
            }
        }

        boolean sameParty(MinecraftServer expectedServer, UUID owner, UUID actor) {
            try {
                var active = currentManager(expectedServer);
                if (active == null) return false;
                var team = ((Optional<?>) effectiveTeam.invokeExact(active, owner)).orElse(null);
                return team != null && (boolean) party.invokeExact(team) && (boolean) valid.invokeExact(team)
                        && isMember(team, owner) && isMember(team, actor);
            } catch (Throwable unavailable) {
                return noGrant(unavailable);
            }
        }

        private Object currentManager(MinecraftServer expectedServer) throws Throwable {
            var entry = (Object) api.invokeExact();
            if (entry == null || !(boolean) loaded.invokeExact(entry)) return null;
            var active = (Object) manager.invokeExact(entry);
            return active != null && (MinecraftServer) server.invokeExact(active) == expectedServer ? active : null;
        }

        private boolean isMember(Object team, UUID player) throws Throwable {
            var standing = (Object) rank.invokeExact(team, player);
            return standing != null && (boolean) member.invokeExact(standing);
        }

        private static boolean noGrant(Throwable unavailable) {
            if (unavailable instanceof Error error && !(error instanceof LinkageError)) throw error;
            return false;
        }
    }
}
