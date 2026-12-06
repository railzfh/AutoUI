package dev.autoui.logistics.registry;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static dev.autoui.logistics.registry.RegistrarRegistry.GLOBAL;
import static org.junit.jupiter.api.Assertions.*;

class RegistrarNetworkTest {
    private static final UUID VIEW = new UUID(1, 2);
    private static final UUID HOST = new UUID(3, 4), SESSION = new UUID(5, 6);

    @Test
    void compileBudgetStatusIsAcceptedAsRegistrarFeedback() {
        assertTrue(RegistrarNetwork.isFeedback(Component.translatable("autoui.registrar.feedback.compile_budget")));
        assertFalse(RegistrarNetwork.isFeedback(Component.translatable("autoui.dag.status.compile_budget")));
        assertFalse(RegistrarNetwork.isFeedback(Component.literal("autoui.registrar.feedback.compile_budget")));
    }

    @Test
    void v29RequestCarriesHostAndSessionAndRejectsStaleFormat() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var device = new UUID(0, 9).toString();
            var request = new RegistrarNetwork.Request(RegistrarNetwork.Op.PORT, "line-7", device, 95, VIEW,
                    RegistrarNetwork.Source.CONSOLE, HOST, SESSION);
            assertEquals("autoui:registrar_request_v29", request.type().id().toString());
            var codec = RegistrarNetwork.Request.CODEC;
            codec.encode(buf, request);
            assertEquals(request, codec.decode(buf));
            for (int bad : new int[]{-1, 96}) {
                buf.writeByte(RegistrarNetwork.Op.PORT.ordinal()).writeUtf("line-7").writeUtf(device).writeVarInt(bad)
                        .writeUUID(VIEW).writeByte(RegistrarNetwork.Source.CONSOLE.ordinal()).writeUUID(HOST).writeUUID(SESSION);
                assertThrows(DecoderException.class, () -> codec.decode(buf));
                buf.clear();
            }
            buf.writeByte(RegistrarNetwork.Op.PORT.ordinal()).writeUtf("line-7").writeUtf("CHEMICAL:LEFT:" + device).writeVarInt(2).writeUUID(VIEW);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
            buf.clear();
            codec.encode(buf, request);
            buf.writeByte(1);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
            buf.clear();
            buf.writeByte(255);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
            buf.clear();
            buf.writeZero(512);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void wandProofCannotBePresentedAsAConsoleSession() {
        assertThrows(IllegalArgumentException.class, () -> new RegistrarNetwork.Request(RegistrarNetwork.Op.SYNC,
                "line-1", "", 0, VIEW, RegistrarNetwork.Source.CONSOLE, HOST, null));
        assertThrows(IllegalArgumentException.class, () -> new RegistrarNetwork.Request(RegistrarNetwork.Op.SYNC,
                "line-1", "", 0, VIEW, RegistrarNetwork.Source.WAND, HOST, SESSION));
    }

    @Test
    void alphaOnePeerDoesNotGetExpandedLibrariesAndTheOptionalRequestRetainsTheSameValidation() {
        assertTrue(RegistrarNetwork.supportsLibrary(512, false));
        assertFalse(RegistrarNetwork.supportsLibrary(513, false));
        assertTrue(RegistrarNetwork.supportsLibrary(1121, true));
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var request = new RegistrarNetwork.Request(RegistrarNetwork.Op.SYNC, "line-7", "", 0, VIEW,
                    RegistrarNetwork.Source.WAND, HOST, null);
            var expanded = new RegistrarNetwork.ExpandedRequest(request);
            assertEquals("autoui:registrar_expanded_request_v29", expanded.type().id().toString());
            RegistrarNetwork.ExpandedRequest.CODEC.encode(buf, expanded);
            assertEquals(request, RegistrarNetwork.Request.CODEC.decode(buf));
            RegistrarNetwork.Request.CODEC.encode(buf, request);
            buf.writeByte(1);
            assertThrows(DecoderException.class, () -> RegistrarNetwork.ExpandedRequest.CODEC.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void responseKeepsOpenAndViewButRejectsMalformedSnapshots() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var snapshot = RegistrarSnapshot.empty();
            var response = new RegistrarNetwork.Response(true, VIEW, snapshot);
            var codec = RegistrarNetwork.Response.CODEC;
            codec.encode(buf, response);
            assertEquals(response, codec.decode(buf));
            snapshot.putString("highlight", "not a boolean");
            buf.writeBoolean(false).writeUUID(VIEW).writeBoolean(false).writeNbt(snapshot);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
            buf.clear();
            buf.writeZero(1024 * 1024);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void activeRowAndLostRowCanShareCoordinatesButMalformedPortModesCannotPass() {
        var library = new RegistrarRegistry().library(new UUID(0, 1));
        var lost = new RegistrarRegistry.Device(new UUID(0, 2), "line-1", BlockPos.ZERO, Direction.NORTH,
                ResourceLocation.withDefaultNamespace("barrel"), true, Map.of());
        library.put(lost.withPorts("line-1", RegistrarPorts.EMPTY.with(23, 1)));
        library.put(new RegistrarRegistry.Device(new UUID(0, 3), "line-1", BlockPos.ZERO, Direction.EAST,
                lost.block(), false, Map.of()).withPorts("line-1", RegistrarPorts.EMPTY.with(23, 2)));
        var state = RegistrarSnapshot.write(library, Map.of("line-1", "Main"), "line-1",
                ResourceLocation.withDefaultNamespace("overworld"), device -> true, device -> List.of());
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var codec = RegistrarNetwork.Response.CODEC;
            codec.encode(buf, new RegistrarNetwork.Response(false, VIEW, state));
            var rows = codec.decode(buf).state().getList("devices", Tag.TAG_COMPOUND);
            assertEquals(2, rows.size());
            assertEquals(1, rows.getCompound(0).getByteArray("ports")[23]);
            assertEquals(2, rows.getCompound(1).getByteArray("ports")[23]);
            var malformed = RegistrarSnapshot.pack(state);
            var live = malformed.getList("devices", Tag.TAG_COMPOUND).getCompound(1);
            live.putByteArray("ports", new byte[23]);
            buf.writeBoolean(false).writeUUID(VIEW).writeBoolean(false).writeNbt(malformed);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
            buf.clear();
            var bytes = new byte[24];
            bytes[6] = 4;
            live.putByteArray("ports", bytes);
            buf.writeBoolean(false).writeUUID(VIEW).writeBoolean(false).writeNbt(malformed);
            assertThrows(DecoderException.class, () -> codec.decode(buf));
        } finally {
            buf.release();
        }
    }

    @Test
    void everyDeviceAndReferenceFitsEvenWithLargeNamesAndResourceIds() {
        var library = new RegistrarRegistry().library(new UUID(0, 1));
        var lines = new LinkedHashMap<String, String>();
        var tags = new LinkedHashMap<String, List<String>>();
        var refs = new ArrayList<RegistrarRegistry.Ref>();
        for (int i = 0; i < 8; i++) {
            var line = "line-" + (Long.MAX_VALUE - i - 1);
            lines.put(line, "\u4e2d".repeat(31) + i);
            refs.add(new RegistrarRegistry.Ref(line, i, 15, -1));
            var scope = library.scope(line);
            var selected = IntStream.range(0, 12).mapToObj(n -> "\u4e2d".repeat(30) + (10 + n)).toList();
            selected.forEach(scope::createTag);
            for (int j = 0; j < 16; j++) scope.createArray("\u540d".repeat(30) + (10 + j));
            tags.put(line, selected.subList(0, i < 4 ? 3 : 2).reversed());
        }
        var id = ResourceLocation.parse("test:" + "x".repeat(251));
        for (int i = 0; i < 513; i++) {
            library.put(new RegistrarRegistry.Device(new UUID(0, i + 1), GLOBAL, BlockPos.ZERO.east(i),
                    Direction.WEST, id, false, tags));
        }
        var state = RegistrarSnapshot.write(library, lines, lines.firstEntry().getKey(), id,
                device -> true, device -> refs);
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var codec = RegistrarNetwork.Response.CODEC;
            codec.encode(buf, new RegistrarNetwork.Response(false, VIEW, state));
            assertTrue(buf.readableBytes() < 1024 * 1024);
            var decoded = codec.decode(buf);
            assertEquals(513, decoded.state().getList("devices", Tag.TAG_COMPOUND).size());
            assertEquals(state, decoded.state());
        } finally {
            buf.release();
        }
    }
}
