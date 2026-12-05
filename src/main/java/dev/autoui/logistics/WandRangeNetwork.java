package dev.autoui.logistics;

import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.ControllerAccess.ActiveGraph;
import dev.autoui.logistics.ControllerAccess.HostRef;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** The visual range does not wait for the potentially large, paged device library. */
public final class WandRangeNetwork {
    private static final UUID NO_SESSION = new UUID(0, 0);
    private static View latest;

    private WandRangeNetwork() {}

    public record View(HostRef host, int radius) implements CustomPacketPayload {
        public static final Type<View> ID = new Type<>(LiveLineNetwork.channel("wand_range"));
        static final StreamCodec<FriendlyByteBuf, View> CODEC = StreamCodec.of((out, view) -> {
            var host = view.host();
            HostToken.CODEC.encode(out, new HostToken(host.hostId(), NO_SESSION, host.dimension().location()));
            out.writeBlockPos(host.pos()).writeByte(view.radius());
        }, buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + 9, "wand range", in -> {
            var token = HostToken.CODEC.decode(in);
            if (!token.sessionId().equals(NO_SESSION)) throw new IllegalArgumentException("Unexpected wand range session");
            return new View(new HostRef(ResourceKey.create(Registries.DIMENSION, token.dimension()), in.readBlockPos(), token.hostId()),
                    in.readUnsignedByte());
        }));

        public View {
            if (host == null || host.hostId().equals(NO_SESSION) || radius < 0 || radius > 64) {
                throw new IllegalArgumentException("Invalid wand range");
            }
        }

        @Override public Type<View> type() { return ID; }
    }

    static void register(PayloadRegistrar registrar) {
        registrar.playToClient(View.ID, View.CODEC, (view, ctx) -> {
            var player = ctx.player();
            if (player.level().dimension().equals(view.host().dimension())
                    && view.host().equals(DeviceRegistrar.binding(DeviceRegistrar.held(player)))) latest = view;
        });
    }

    public static int radius(HostRef host) {
        return latest != null && latest.host().equals(host) ? latest.radius() : 0;
    }

    public static void clear() { latest = null; }

    public static void retain(HostRef held) {
        if (latest != null && !latest.host().equals(held)) clear();
    }

    static void changed(ServerLevel level, HostRef host) {
        for (var player : List.copyOf(level.players())) {
            if (!LiveLineNetwork.supports(player, View.ID) || !holding(player, host)) continue;
            send(player, host, ControllerAccess.boundReadGraph(player, host));
        }
    }

    static void send(ServerPlayer player, HostRef host, ActiveGraph graph) {
        if (!LiveLineNetwork.supports(player, View.ID) || !holding(player, host)) return;
        int radius = graph != null && graph.role().canRead() && host.equals(graph.hostRef())
                ? graph.scope().controllerRadius() : 0;
        PacketDistributor.sendToPlayer(player, new View(host, radius));
    }

    private static boolean holding(ServerPlayer player, HostRef host) {
        return player.serverLevel().dimension().equals(host.dimension())
                && Objects.equals(host, DeviceRegistrar.binding(DeviceRegistrar.held(player)));
    }
}
