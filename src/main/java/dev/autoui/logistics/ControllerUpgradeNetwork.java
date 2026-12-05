package dev.autoui.logistics;

import dev.autoui.item.FactoryUpgrades;
import dev.autoui.logistics.ControllerAccess.ActiveGraph;
import dev.autoui.logistics.ControllerUpgrades.Action;
import dev.autoui.logistics.ControllerUpgrades.Result;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.Objects;
import java.util.UUID;
import java.util.function.IntUnaryOperator;

import static dev.autoui.logistics.ControllerUpgrades.MAX_ARRAY;
import static dev.autoui.logistics.ControllerUpgrades.MAX_SPEED;
import static dev.autoui.logistics.ControllerUpgrades.MAX_THROUGHPUT;

/** A fixed-size inspection and transaction receipt for one issued controller session. */
public final class ControllerUpgradeNetwork {
    private static final Action[] ACTIONS = Action.values();
    private static final Result[] RESULTS = Result.values();
    private static final ControllerRole[] ROLES = ControllerRole.values();
    private static View latest;
    private static Request awaiting;

    private ControllerUpgradeNetwork() {}

    public record Request(HostToken token, UUID requestId, long revision, long quoteRevision, Action action) implements CustomPacketPayload {
        public static final Type<Request> ID = new Type<>(LiveLineNetwork.channel("controller_upgrade_request"));
        static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of((out, request) -> {
            HostToken.CODEC.encode(out, request.token());
            out.writeUUID(request.requestId()).writeLong(request.revision()).writeLong(request.quoteRevision())
                    .writeByte(request.action() == null ? 0 : request.action().ordinal() + 1);
        }, buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + 33, "controller upgrade request", in -> {
            var token = HostToken.CODEC.decode(in);
            var id = in.readUUID();
            long revision = in.readLong();
            long quoteRevision = in.readLong();
            int op = DagNetwork.readRange(in, 0, ACTIONS.length, "upgrade operation");
            return new Request(token, id, revision, quoteRevision, op == 0 ? null : ACTIONS[op - 1]);
        }));

        public Request {
            Objects.requireNonNull(token);
            Objects.requireNonNull(requestId);
            if (action == null ? revision != -1 || quoteRevision != -1 : revision < 0 || quoteRevision < 0) {
                throw new IllegalArgumentException("Invalid upgrade revision");
            }
        }

        public static Request read(HostToken token, UUID requestId) { return new Request(token, requestId, -1, -1, null); }

        @Override public Type<Request> type() { return ID; }
    }

    public record Track(int level, int effective, int next, int cost) {
        public Track {
            if (level < 0 || level > MAX_SPEED || effective < 1 || next < 0 || cost < 0 || next == 0 && cost != 0) {
                throw new IllegalArgumentException("Invalid upgrade track");
            }
        }

        public boolean hasNext() { return next != 0; }
        public int shortfall(int chips) { return Math.max(0, cost - chips); }

        private void write(FriendlyByteBuf out) {
            out.writeByte(level).writeVarInt(effective).writeVarInt(next).writeVarInt(cost);
        }

        private static Track read(FriendlyByteBuf in) {
            return new Track(in.readUnsignedByte(), in.readVarInt(), in.readVarInt(), in.readVarInt());
        }
    }

    public record Range(int tier, int base, int tier1, int tier2, boolean hasT1, boolean hasT2) {
        public Range {
            if (tier < 0 || tier > 2 || !validRadius(base) || !validRadius(tier1) || !validRadius(tier2)) {
                throw new IllegalArgumentException("Invalid range slot");
            }
        }

        private static boolean validRadius(int radius) { return radius >= 1 && radius <= 64; }

        public int radius(int tier) {
            return switch (tier) {
                case 0 -> base;
                case 1 -> tier1;
                case 2 -> tier2;
                default -> throw new IllegalArgumentException("Invalid range tier");
            };
        }

        public boolean hasCard(int tier) { return tier == 1 ? hasT1 : tier == 2 && hasT2; }

        private void write(FriendlyByteBuf out) {
            out.writeByte(tier).writeByte(base).writeByte(tier1).writeByte(tier2).writeBoolean(hasT1).writeBoolean(hasT2);
        }

        private static Range read(FriendlyByteBuf in) {
            return new Range(in.readUnsignedByte(), in.readUnsignedByte(), in.readUnsignedByte(), in.readUnsignedByte(),
                    DagNetwork.readFlag(in, "first range card"), DagNetwork.readFlag(in, "second range card"));
        }
    }

    public record Power(boolean enabled, int storedFe, int capacityFe) {
        public Power {
            if (storedFe < 0 || capacityFe < storedFe || !enabled && capacityFe != 0) {
                throw new IllegalArgumentException("Invalid controller power");
            }
        }
    }

    public record Summary(long revision, long quoteRevision, Track speed, Track throughput, Track array, Range range, int chips, Power power) {
        public Summary {
            Objects.requireNonNull(range);
            Objects.requireNonNull(power);
            if (revision < 0 || quoteRevision < 0 || chips < 0 || !validTrack(speed, MAX_SPEED)
                    || !validTrack(throughput, MAX_THROUGHPUT) || !validTrack(array, MAX_ARRAY)) {
                throw new IllegalArgumentException("Invalid upgrade summary");
            }
        }

        private static boolean validTrack(Track track, int max) {
            return track.level() <= max && track.hasNext() == (track.level() < max);
        }

        private void write(FriendlyByteBuf out) {
            out.writeLong(revision).writeLong(quoteRevision);
            speed.write(out);
            throughput.write(out);
            array.write(out);
            range.write(out);
            out.writeVarInt(chips).writeBoolean(power.enabled()).writeVarInt(power.storedFe()).writeVarInt(power.capacityFe());
        }

        private static Summary read(FriendlyByteBuf in) {
            return new Summary(in.readLong(), in.readLong(), Track.read(in), Track.read(in), Track.read(in), Range.read(in), in.readVarInt(),
                    new Power(DagNetwork.readFlag(in, "power enabled"), in.readVarInt(), in.readVarInt()));
        }
    }

    public record View(HostToken token, UUID requestId, ControllerRole role, Result result, Summary summary)
            implements CustomPacketPayload {
        public static final Type<View> ID = new Type<>(LiveLineNetwork.channel("controller_upgrade_view"));
        static final StreamCodec<FriendlyByteBuf, View> CODEC = StreamCodec.of((out, view) -> {
            HostToken.CODEC.encode(out, view.token());
            out.writeUUID(view.requestId()).writeByte(view.role().ordinal())
                    .writeByte(view.result() == null ? 0 : view.result().ordinal() + 1);
            if (view.summary() != null) view.summary().write(out);
        }, buf -> DagNetwork.decodeBounded(buf, HostToken.MAX_WIRE_BYTES + 104, "controller upgrade view", in -> {
            var token = HostToken.CODEC.decode(in);
            var id = in.readUUID();
            var role = ROLES[DagNetwork.readRange(in, 0, ROLES.length - 1, "upgrade actor role")];
            int result = DagNetwork.readRange(in, 0, RESULTS.length, "upgrade result");
            return new View(token, id, role, result == 0 ? null : RESULTS[result - 1], role.canRead() ? Summary.read(in) : null);
        }));

        public View {
            Objects.requireNonNull(token);
            Objects.requireNonNull(requestId);
            if (role.canRead() != (summary != null) || !role.canRead() && result != Result.DENIED && result != Result.STALE) {
                throw new IllegalArgumentException("Invalid upgrade receipt");
            }
        }

        @Override public Type<View> type() { return ID; }
    }

    public static View view(HostToken token) {
        return latest != null && latest.token().equals(token) && token.equals(LiveLineNetwork.hostToken()) ? latest : null;
    }

    public static void send(Request request) {
        if (!request.token().equals(LiveLineNetwork.hostToken())) return;
        awaiting = request;
        PacketDistributor.sendToServer(request);
    }

    static void clear() {
        latest = null;
        awaiting = null;
    }

    static boolean accepts(Request pending, View known, View reply) {
        return pending != null && pending.token().equals(reply.token()) && pending.requestId().equals(reply.requestId())
                && (known == null || !known.token().equals(reply.token()) || known.summary() == null || reply.summary() == null
                    || reply.summary().revision() >= known.summary().revision());
    }

    static void register(PayloadRegistrar registrar) {
        registrar.playToServer(Request.ID, Request.CODEC, (req, ctx) -> {
            if (!(ctx.player() instanceof ServerPlayer player) || !LiveLineNetwork.supports(player, View.ID)) return;
            var lane = req.action() == null ? LineRequestLimits.Lane.UPGRADE_READ : LineRequestLimits.Lane.UPGRADE_WRITE;
            if (LineRequestLimits.admit(player, lane)) PacketDistributor.sendToPlayer(player, handle(player, req));
        });
        registrar.playToClient(View.ID, View.CODEC, (view, ctx) -> {
            if (view.token().equals(LiveLineNetwork.hostToken()) && accepts(awaiting, latest, view)) {
                latest = view;
                awaiting = null;
            }
        });
    }

    private static View handle(ServerPlayer player, Request req) {
        var graph = ControllerAccess.activeGraph(player);
        var result = rejection(graph, req.token());
        if (result != null) return redacted(req, result);
        var entity = entity(graph);
        if (entity == null) return redacted(req, Result.DENIED);
        var state = entity.upgrades();
        if (req.action() != null) {
            if (!graph.role().canWrite()) result = Result.DENIED;
            else if (state.revision() != req.revision()) result = Result.STALE;
            else {
                result = ControllerUpgrades.apply(player, req.token().hostId(), req.token().sessionId(),
                        req.revision(), req.quoteRevision(), req.action());
                if (result == Result.APPLIED && state.rangeTier() != entity.upgrades().rangeTier()) {
                    RegistrarSessions.rangeChanged(graph.scope().level(), graph.hostRef());
                }
            }
            graph = ControllerAccess.activeGraph(player);
            var rejected = rejection(graph, req.token());
            if (rejected != null) return redacted(req, rejected);
            entity = entity(graph);
            if (entity == null) return redacted(req, Result.DENIED);
            state = entity.upgrades();
        }
        return new View(req.token(), req.requestId(), graph.role(), result, summary(player, entity, state));
    }

    private static Result rejection(ActiveGraph graph, HostToken expected) {
        if (!graph.role().canRead()) return Result.DENIED;
        if (!expected.equals(LiveLineNetwork.token(graph))) return Result.STALE;
        return graph.scope().anchorAvailable() ? null : Result.DENIED;
    }

    private static FactoryController.Entity entity(ActiveGraph graph) {
        var entity = FactoryController.loaded(graph.scope().level(), graph.hostRef().pos());
        return entity != null && graph.hostId().equals(entity.controllerId()) && graph.ownerId().equals(entity.ownerId()) ? entity : null;
    }

    private static View redacted(Request req, Result result) {
        return new View(req.token(), req.requestId(), ControllerRole.DENIED, result, null);
    }

    private static Summary summary(ServerPlayer player, FactoryController.Entity entity, ControllerUpgrades.State state) {
        var levels = state.levels();
        var rules = FactoryServerConfig.published();
        var balance = rules.balance();
        var power = entity.powerSnapshot();
        int chips = 0;
        boolean hasT1 = false, hasT2 = false;
        var inventory = player.getInventory();
        for (int slot = 0; slot < Inventory.INVENTORY_SIZE; slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(FactoryUpgrades.CHIP.get())) chips += stack.getCount();
            else if (stack.is(FactoryUpgrades.T1.get())) hasT1 = true;
            else if (stack.is(FactoryUpgrades.T2.get())) hasT2 = true;
        }
        return new Summary(state.revision(), rules.revision(),
                track(levels.speed(), MAX_SPEED, balance::speedTicks, balance::speedCost),
                track(levels.throughput(), MAX_THROUGHPUT, balance::throughputMultiplier, balance::throughputCost),
                track(levels.array(), MAX_ARRAY, balance::arrayMembers, balance::arrayCost),
                new Range(state.rangeTier(), balance.radius(0), balance.radius(1), balance.radius(2), hasT1, hasT2),
                chips, new Power(power.enabled(), power.storedFe(), power.capacityFe()));
    }

    private static Track track(int level, int maximum, IntUnaryOperator value, IntUnaryOperator price) {
        return level == maximum ? new Track(level, value.applyAsInt(level), 0, 0)
                : new Track(level, value.applyAsInt(level), value.applyAsInt(level + 1), price.applyAsInt(level));
    }
}
