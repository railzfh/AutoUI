package dev.autoui.logistics;

import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceLocation;

import java.util.Objects;
import java.util.UUID;

/** The controller identity and one server-issued session within a connection. */
public record HostToken(UUID hostId, UUID sessionId, ResourceLocation dimension) {
    private static final int MAX_DIMENSION_LENGTH = 128;
    public static final int MAX_WIRE_BYTES = 2 * Long.BYTES * 2 + 2 + MAX_DIMENSION_LENGTH;

    public static final StreamCodec<FriendlyByteBuf, HostToken> CODEC = StreamCodec.of(
            (buf, token) -> buf.writeUUID(token.hostId).writeUUID(token.sessionId)
                    .writeUtf(token.dimension.toString(), MAX_DIMENSION_LENGTH), buf -> {
                var host = buf.readUUID();
                var session = buf.readUUID();
                var raw = buf.readUtf(MAX_DIMENSION_LENGTH);
                var dimension = ResourceLocation.tryParse(raw);
                if (dimension == null || !raw.equals(dimension.toString())) {
                    throw new DecoderException("Invalid host dimension");
                }
                return new HostToken(host, session, dimension);
            });

    public HostToken {
        Objects.requireNonNull(hostId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(dimension);
        if (dimension.getNamespace().isEmpty() || dimension.getPath().isEmpty()
                || dimension.toString().length() > MAX_DIMENSION_LENGTH) {
            throw new IllegalArgumentException("Invalid host dimension");
        }
    }

    int wireBytes() {
        int length = dimension.toString().length(); // ResourceLocation is ASCII.
        return 4 * Long.BYTES + VarInt.getByteSize(length) + length;
    }
}
