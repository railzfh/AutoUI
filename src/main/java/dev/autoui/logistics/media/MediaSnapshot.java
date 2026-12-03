package dev.autoui.logistics.media;

import dev.autoui.logistics.LiveLineNetwork.Availability;
import dev.autoui.logistics.media.MediaLinkSpec.Endpoint;
import dev.autoui.logistics.media.MediaLinkSpec.FluidFilter;
import dev.autoui.logistics.media.MediaLinkSpec.Side;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;

/** The two fixed slots in a live line snapshot. Amounts and rates use the slot's media unit. */
public record MediaSnapshot(Link energy, Link fluid) {
    public static final MediaSnapshot EMPTY = new MediaSnapshot(Link.empty(MediaKind.ENERGY), Link.empty(MediaKind.FLUID));

    public record Port(Endpoint endpoint, ResourceLocation blockId, Availability availability, long amount, long capacity) {
        static Port unknown(Endpoint endpoint) {
            return new Port(endpoint, null, endpoint == null ? Availability.UNBOUND : Availability.UNKNOWN, -1, -1);
        }

        public boolean bound() { return endpoint != null; }
        public boolean hasStorage() { return amount >= 0 && capacity >= 0; }
    }

    public record Link(MediaKind kind, Port source, Port target, int budget, FluidFilter filter, boolean running,
                       MediaTransferStatus status, int moved, int lost, double rate) {
        private static Link empty(MediaKind kind) {
            return new Link(kind, Port.unknown(null), Port.unknown(null), kind.defaultBudget(), null, false, null, 0, 0, 0);
        }

        public String id() { return kind.slotId(); }
        public boolean complete() { return source.bound() && target.bound(); }
        public boolean configured() { return source.bound() || target.bound() || filter != null; }
        public boolean flowing() { return running && status == MediaTransferStatus.MOVED && moved > 0 && lost == 0 && rate > 0; }
        public boolean fault() { return MediaSnapshot.fault(running, lost, status, source, target); }
    }

    public Link link(MediaKind kind) { return switch (kind) { case ENERGY -> energy; case FLUID -> fluid; }; }

    static boolean fault(boolean running, int lost, MediaTransferStatus status, Port source, Port target) {
        return lost > 0 || running && (source.availability().fault() || target.availability().fault()
                || status == MediaTransferStatus.UNAVAILABLE || status == MediaTransferStatus.BLOCKED
                || status == MediaTransferStatus.REJECTED);
    }

    public void write(FriendlyByteBuf buf) {
        writeLink(buf, energy);
        writeLink(buf, fluid);
    }

    public static MediaSnapshot read(FriendlyByteBuf buf) {
        return new MediaSnapshot(readLink(buf, MediaKind.ENERGY), readLink(buf, MediaKind.FLUID));
    }

    private static void writeLink(FriendlyByteBuf buf, Link link) {
        writePort(buf, link.source());
        writePort(buf, link.target());
        buf.writeVarInt(link.budget()).writeNullable(link.filter(), (out, filter) -> out.writeUtf(filter.rule(), FluidFilter.MAX_LENGTH));
        buf.writeBoolean(link.running());
        buf.writeNullable(link.status(), FriendlyByteBuf::writeEnum);
        buf.writeVarInt(link.moved()).writeVarInt(link.lost()).writeDouble(link.rate());
    }

    private static Link readLink(FriendlyByteBuf buf, MediaKind kind) {
        var source = readPort(buf);
        var target = readPort(buf);
        int budget = buf.readVarInt();
        var filter = buf.readNullable(in -> {
            try {
                return new FluidFilter(in.readUtf(FluidFilter.MAX_LENGTH));
            } catch (IllegalArgumentException e) {
                throw new DecoderException("Invalid media filter", e);
            }
        });
        boolean running = buf.readBoolean();
        var status = buf.readNullable(in -> readEnum(in, MediaTransferStatus.values()));
        int moved = buf.readVarInt();
        int lost = buf.readVarInt();
        double rate = buf.readDouble();
        var spec = new MediaLinkSpec(kind.slotId(), kind, source.endpoint(), target.endpoint(), running, budget, filter);
        if (budget != spec.budget() || moved < 0 || moved > budget || lost < 0
                || !Double.isFinite(rate) || rate < 0 || kind == MediaKind.ENERGY && filter != null
                || (running || source.bound() && target.bound()) && spec.validate() != MediaLinkSpec.Validation.VALID) {
            throw new DecoderException("Invalid media link snapshot");
        }
        return new Link(kind, source, target, budget, filter, running, status, moved, lost, rate);
    }

    private static void writePort(FriendlyByteBuf buf, Port port) {
        buf.writeBoolean(port.bound());
        if (!port.bound()) return;
        var endpoint = port.endpoint();
        buf.writeBlockPos(new BlockPos(endpoint.x(), endpoint.y(), endpoint.z())).writeEnum(endpoint.side());
        buf.writeNullable(port.blockId(), FriendlyByteBuf::writeResourceLocation);
        buf.writeEnum(port.availability()).writeVarLong(port.amount()).writeVarLong(port.capacity());
    }

    private static Port readPort(FriendlyByteBuf buf) {
        if (!buf.readBoolean()) return Port.unknown(null);
        var pos = buf.readBlockPos();
        var endpoint = new Endpoint(pos.getX(), pos.getY(), pos.getZ(), readEnum(buf, Side.values()));
        return new Port(endpoint, buf.readNullable(FriendlyByteBuf::readResourceLocation),
                readEnum(buf, Availability.values()), buf.readVarLong(), buf.readVarLong());
    }

    public static <E extends Enum<E>> E readEnum(FriendlyByteBuf buf, E[] options) {
        int ordinal = buf.readVarInt();
        if (ordinal < 0 || ordinal >= options.length) throw new DecoderException("Invalid media enum ordinal");
        return options[ordinal];
    }
}
