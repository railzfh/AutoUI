package dev.autoui.logistics.registry;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraph.Port;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

/** A device's draft on one canvas. Graph ports are the projection of its nonzero modes. */
public record RegistrarPorts(long modes) {
    public static final RegistrarPorts EMPTY = new RegistrarPorts(0);
    private static final MediaType[] MEDIA = MediaType.values();
    public static final int COUNT = DagGraph.MAX_PORTS_PER_NODE, MODE_COUNT = 4;

    public RegistrarPorts {
        if ((modes >>> (COUNT * 2)) != 0) throw new IllegalArgumentException("Invalid registrar ports");
    }

    public static RegistrarPorts fromBytes(byte[] bytes) {
        if (bytes.length != COUNT) throw new IllegalArgumentException("Invalid registrar port count");
        long bits = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] < 0 || bytes[i] >= MODE_COUNT) throw new IllegalArgumentException("Invalid registrar port mode");
            bits |= (long) bytes[i] << (i * 2);
        }
        return new RegistrarPorts(bits);
    }

    public static RegistrarPorts fromGraph(List<Port> ports) {
        long bits = 0;
        for (var port : ports) bits |= (long) port.mode() << (index(port.type(), port.face()) * 2);
        return new RegistrarPorts(bits);
    }

    public RegistrarPorts with(int index, int mode) {
        if (index < 0 || index >= COUNT || mode < 0 || mode >= MODE_COUNT) throw new IllegalArgumentException("Invalid registrar port");
        int shift = index * 2;
        return new RegistrarPorts((modes & ~(3L << shift)) | ((long) mode << shift));
    }

    public byte[] bytes() {
        var bytes = new byte[COUNT];
        for (int i = 0; i < COUNT; i++) bytes[i] = (byte) mode(i);
        return bytes;
    }

    public List<Port> project(int node) {
        var ports = new ArrayList<Port>();
        for (int i = 0; i < COUNT; i++) {
            int mode = mode(i);
            if (mode != 0) ports.add(new Port(node, media(i), face(i).code(), mode));
        }
        return ports;
    }

    public boolean allows(MediaType media, int face, boolean output) {
        return (mode(index(media, face)) & (output ? Port.OUTPUT : Port.INPUT)) != 0;
    }

    private int mode(int index) { return (int) (modes >>> (index * 2)) & (MODE_COUNT - 1); }

    public static MediaType media(int index) { return MEDIA[index / DagGraph.FACE_COUNT]; }
    public static RelativeFace face(int index) { return RelativeFace.fromCode(index % DagGraph.FACE_COUNT); }
    private static int index(MediaType media, int face) { return media.ordinal() * DagGraph.FACE_COUNT + face; }

    /** Vanilla cooking adapters expose the ingredient inlet and result outlet; fuel inventory is isolated. */
    public static int allowedModes(ResourceLocation block, MediaType media, RelativeFace face) {
        if (block == null || "autoui".equals(block.getNamespace()) && "stock_relay".equals(block.getPath())) return 0;
        if (media != MediaType.ITEM || !"minecraft".equals(block.getNamespace())) return Port.BOTH;
        return switch (block.getPath()) {
            case "furnace", "blast_furnace", "smoker" -> switch (face) {
                case UP -> Port.INPUT;
                case DOWN -> Port.OUTPUT;
                default -> 0;
            };
            default -> Port.BOTH;
        };
    }
}
