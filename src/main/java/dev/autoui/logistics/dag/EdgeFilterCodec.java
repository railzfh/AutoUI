package dev.autoui.logistics.dag;

import dev.autoui.logistics.dag.EdgeFilter.ComponentMode;
import dev.autoui.logistics.dag.EdgeFilter.Mode;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import net.minecraft.core.HolderLookup;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Shared compact rule body for persistence and graph snapshots. */
public final class EdgeFilterCodec {
    public static final int MARKER = 255;
    public static final int MAX_SELECTION_BYTES = 3 + DagGraph.MAX_ALLOW * (Short.BYTES + EdgeFilter.MAX_SELECTOR_LENGTH);
    private static final Mode[] MODES = Mode.values();
    private static final ComponentMode[] COMPONENT_MODES = ComponentMode.values();

    private EdgeFilterCodec() {}

    public static void write(DataOutput output, EdgeFilter filter) throws IOException {
        if (filter.isEmpty()) throw new IllegalArgumentException("No advanced filter");
        writeSelection(output, filter.selection());
        filter.writeComponents(output);
    }

    public static EdgeFilter read(DataInput input, MediaType media, HolderLookup.Provider registries) throws IOException {
        if (media == MediaType.ENERGY) throw new IllegalArgumentException("FE cannot filter material");
        var selection = readSelection(input);
        if (selection.isEmpty()) throw new IllegalArgumentException("Missing advanced filter selectors");
        if (media == MediaType.CHEMICAL && selection.isExact()) {
            throw new IllegalArgumentException("Chemical filters cannot match components");
        }
        int length = input.readUnsignedShort();
        if (media == MediaType.CHEMICAL && length != 0) throw new IllegalArgumentException("Chemical filters cannot store a patch");
        if (length > EdgeFilter.MAX_PATCH_BYTES) throw new IllegalArgumentException("Component patch exceeds size limit");
        var bytes = new byte[length];
        input.readFully(bytes);
        return EdgeFilter.decode(media, selection, bytes, registries);
    }

    public static void writeSelection(DataOutput output, Selection selection) throws IOException {
        output.writeByte(selection.mode().ordinal());
        output.writeByte(selection.components().ordinal());
        output.writeByte(selection.selectors().size());
        for (var selector : selection.selectors()) output.writeUTF(selector);
    }

    public static Selection readSelection(DataInput input) throws IOException {
        int mode = input.readUnsignedByte(), components = input.readUnsignedByte(), count = input.readUnsignedByte();
        if (mode >= MODES.length || components >= COMPONENT_MODES.length || count > DagGraph.MAX_ALLOW) {
            throw new IllegalArgumentException("Invalid edge filter mode or count");
        }
        var selectors = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            int length = input.readUnsignedShort();
            if (length > EdgeFilter.MAX_SELECTOR_LENGTH) throw new IllegalArgumentException("Selector exceeds size limit");
            var bytes = new byte[length];
            input.readFully(bytes);
            selectors.add(new String(bytes, StandardCharsets.US_ASCII));
        }
        return new Selection(MODES[mode], COMPONENT_MODES[components], selectors);
    }
}
