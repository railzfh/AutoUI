package dev.autoui.logistics;

import dev.autoui.AutoUi;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

@EventBusSubscriber(modid = AutoUi.ID)
public final class LiveLineNetwork {
    private LiveLineNetwork() {}

    public enum Action { SYNC, BIND_SOURCE, BIND_TARGET, START, STOP, RECOVER }
    public enum Status { UNAUTHORIZED, UNBOUND, PAUSED, WAITING, MOVED, EMPTY, BLOCKED, UNAVAILABLE }
    public record Endpoint(BlockPos pos, Direction side) {}

    public record Request(Action action) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "line_request"));
        private static final StreamCodec<RegistryFriendlyByteBuf, Request> CODEC =
                StreamCodec.of((buf, req) -> buf.writeEnum(req.action()), buf -> new Request(buf.readEnum(Action.class)));

        @Override
        public Type<Request> type() { return ID; }
    }

    public record Snapshot(Endpoint source, Endpoint target, boolean running, Status status, int moved, int pending)
            implements CustomPacketPayload {
        public static final Type<Snapshot> ID = new Type<>(ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "line_snapshot"));
        private static final StreamCodec<RegistryFriendlyByteBuf, Snapshot> CODEC = StreamCodec.of(
                (buf, snap) -> {
                    encode(buf, snap.source());
                    encode(buf, snap.target());
                    buf.writeBoolean(snap.running()).writeEnum(snap.status()).writeVarInt(snap.moved()).writeVarInt(snap.pending());
                },
                buf -> new Snapshot(decode(buf), decode(buf), buf.readBoolean(), buf.readEnum(Status.class),
                        buf.readVarInt(), buf.readVarInt()));

        @Override
        public Type<Snapshot> type() { return ID; }

        private static void encode(RegistryFriendlyByteBuf buf, Endpoint endpoint) {
            buf.writeBoolean(endpoint != null);
            if (endpoint != null) buf.writeBlockPos(endpoint.pos()).writeEnum(endpoint.side());
        }

        private static Endpoint decode(RegistryFriendlyByteBuf buf) {
            return buf.readBoolean() ? new Endpoint(buf.readBlockPos(), buf.readEnum(Direction.class)) : null;
        }
    }

    private static Snapshot lastSnapshot;

    public static Snapshot snapshot() { return lastSnapshot; }
    public static void clearSnapshot() { lastSnapshot = null; }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar("1").optional();
        registrar.playToServer(Request.ID, Request.CODEC, (req, ctx) -> {
            if (ctx.player() instanceof ServerPlayer player) LiveLineService.handle(player, req.action());
        });
        registrar.playToClient(Snapshot.ID, Snapshot.CODEC, (snap, ctx) -> lastSnapshot = snap);
    }
}
