package dev.autoui.logistics.registry;

import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import dev.autoui.logistics.registry.RegistrarRegistry.Library;
import dev.autoui.logistics.registry.RegistrarRegistry.Ref;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

import static dev.autoui.logistics.registry.RegistrarRegistry.*;

/** UI projection only. Write authority is never inferred from a snapshot. */
public final class RegistrarSnapshot {
    private RegistrarSnapshot() {}

    public record Authority(UUID host, BlockPos anchor, boolean writable, int radius, UUID consoleSession) {
        public Authority {
            if (host == null || RegistrarNetwork.NO_VIEW.equals(host) || anchor == null || !validPosition(anchor)
                    || radius < 1 || radius > 64 || RegistrarNetwork.NO_VIEW.equals(consoleSession)) throw invalid();
            anchor = anchor.immutable();
        }
    }

    public static Authority authority(CompoundTag tag) {
        if (!tag.contains("host") && !tag.contains("anchor") && !tag.contains("writable") && !tag.contains("radius")
                && !tag.contains("consoleSession")) return null;
        bool(tag, "writable");
        if (!tag.hasUUID("host") || !tag.contains("anchor", Tag.TAG_LONG)
                || tag.contains("consoleSession") && !tag.hasUUID("consoleSession")) throw invalid();
        return new Authority(tag.getUUID("host"), BlockPos.of(tag.getLong("anchor")), tag.getBoolean("writable"),
                number(tag, "radius", 1, 64), tag.hasUUID("consoleSession") ? tag.getUUID("consoleSession") : null);
    }

    public static CompoundTag empty() {
        var tag = new CompoundTag();
        tag.putString("scope", "");
        tag.putString("line", "");
        tag.putString("dimension", "");
        tag.put("selectedTags", new ListTag());
        tag.putInt("array", -1);
        tag.putString("rebind", "");
        tag.putBoolean("delete", false);
        tag.putBoolean("highlight", false);
        tag.putString("filter", RegistrarConfig.Filter.ALL.name());
        tag.putString("filterValue", "");
        tag.put("scopes", new ListTag());
        tag.put("devices", new ListTag());
        return tag;
    }

    public static CompoundTag write(Library owner, Map<String, String> lines, String active, ResourceLocation dimension,
                                    Predicate<Device> accessible, Function<Device, List<Ref>> references) {
        return write(owner, lines, active, dimension, accessible, references, null);
    }

    public static CompoundTag write(Library owner, Map<String, String> lines, String active, ResourceLocation dimension,
                                    Predicate<Device> accessible, Function<Device, List<Ref>> references, Authority authority) {
        var tag = header(owner, lines, active, dimension, references, authority);
        var devices = new ListTag();
        for (var device : owner.devices()) {
            // A tombstone describes its owner's saved binding, not the new contents of that location.
            if (!device.lost() && !accessible.test(device)) continue;
            devices.add(writeDevice(device, dimension.toString(), active, references.apply(device)));
        }
        tag.put("devices", devices);
        return tag;
    }

    static CompoundTag header(Library owner, Map<String, String> lines, String active, ResourceLocation dimension,
                              Function<Device, List<Ref>> references, Authority authority) {
        var tag = empty();
        if (authority != null) {
            tag.putUUID("host", authority.host());
            tag.putLong("anchor", authority.anchor().asLong());
            tag.putBoolean("writable", authority.writable());
            tag.putInt("radius", authority.radius());
            if (authority.consoleSession() != null) tag.putUUID("consoleSession", authority.consoleSession());
        }
        var config = owner.config();
        var state = config.state();
        var target = config.scope(active);
        if (!GLOBAL.equals(target) && !lines.containsKey(target)) target = active;
        var scope = owner.scope(target);
        tag.putString("scope", target);
        tag.putString("line", active);
        tag.putString("dimension", dimension.toString());
        tag.put("selectedTags", writeNames(state.tags().stream().filter(scope.tags()::contains).toList()));
        if (scope.array(state.array()) != null) tag.putInt("array", state.array());
        var rebind = owner.device(state.rebind());
        if (rebind != null && rebind.lost() && visibleIn(rebind, target, references.apply(rebind))) {
            tag.putString("rebind", rebind.id().toString());
        }
        tag.putBoolean("delete", config.deleting());
        tag.putBoolean("highlight", state.highlight());
        var filter = state.filter();
        var value = state.filterValue();
        if (filter == RegistrarConfig.Filter.TAG && !scope.tags().contains(value)
                || filter == RegistrarConfig.Filter.ARRAY && !arrayExists(scope, value)) {
            filter = RegistrarConfig.Filter.ALL;
            value = "";
        }
        tag.putString("filter", filter.name());
        tag.putString("filterValue", value);

        var scopes = new ListTag();
        lines.forEach((id, name) -> scopes.add(writeScope(id, name, owner.scope(id))));
        scopes.add(writeScope(GLOBAL, GLOBAL, owner.scope(GLOBAL)));
        tag.put("scopes", scopes);
        return tag;
    }

    private static boolean arrayExists(RegistrarScope scope, String id) {
        try {
            return scope.array(Integer.parseInt(id)) != null;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static CompoundTag writeScope(String id, String name, RegistrarScope scope) {
        var tag = new CompoundTag();
        tag.putString("id", id);
        tag.putString("name", name);
        tag.putInt("color", scope.color());
        tag.put("tags", writeNames(scope.tags()));
        var arrays = new ListTag();
        for (var array : scope.arrays()) {
            var row = new CompoundTag();
            row.putInt("id", array.id());
            row.putString("name", array.name());
            arrays.add(row);
        }
        tag.put("arrays", arrays);
        return tag;
    }

    static CompoundTag writeDevice(Device device, String dimension, String active, List<Ref> refs) {
        var tag = new CompoundTag();
        tag.putString("id", device.id().toString());
        tag.putString("scope", device.scope());
        tag.putString("dimension", dimension);
        tag.putLong("pos", device.pos().asLong());
        tag.putString("front", device.front().getName());
        tag.putString("block", device.block().toString());
        tag.putString("status", device.lost() ? "LOST" : "ACTIVE");
        tag.putByteArray("ports", device.ports(device.shared() ? active : device.scope()).bytes());
        tag.put("tags", writeTags(device.tags()));
        var rows = new ListTag();
        for (var ref : refs) {
            var row = new CompoundTag();
            row.putString("line", ref.line());
            row.putInt("node", ref.node());
            row.putInt("member", ref.member());
            row.putInt("array", ref.array());
            rows.add(row);
        }
        tag.put("refs", rows);
        return tag;
    }

    // The public NBT still contains tag names and dimensions; on the wire scope presets and the dimension are shared.
    static CompoundTag pack(CompoundTag snapshot) {
        var packet = snapshot.copy();
        var presets = presets(packet);
        for (var raw : compounds(packet, "devices")) packDevice((CompoundTag) raw, presets);
        return packet;
    }

    static CompoundTag packDevice(CompoundTag row, Map<String, List<String>> presets) {
        row.remove("dimension");
        var tags = row.getCompound("tags");
        var encoded = new CompoundTag();
        for (var key : tags.getAllKeys()) {
            var available = presets.get(key);
            if (available == null) throw invalid();
            var selected = names(tags, key);
            var indices = new byte[selected.size()];
            for (int i = 0; i < indices.length; i++) {
                int index = available.indexOf(selected.get(i));
                if (index == -1) throw invalid();
                indices[i] = (byte) index;
            }
            encoded.putByteArray(key, indices);
        }
        row.put("tags", encoded);
        return row;
    }

    static CompoundTag unpack(CompoundTag packet) {
        var presets = presets(packet);
        var dimension = text(packet, "dimension", MAX_RESOURCE);
        for (var raw : compounds(packet, "devices")) {
            var row = (CompoundTag) raw;
            row.putString("dimension", dimension);
            if (!(row.get("tags") instanceof CompoundTag encoded) || encoded.size() > MAX_SCOPES) throw invalid();
            var tags = new CompoundTag();
            int total = 0;
            for (var key : encoded.getAllKeys()) {
                var available = presets.get(key);
                var indices = encoded.getByteArray(key);
                if (available == null || !encoded.contains(key, Tag.TAG_BYTE_ARRAY)
                        || indices.length == 0 || indices.length > MAX_TAGS || (total += indices.length) > MAX_DEVICE_TAGS) {
                    throw invalid();
                }
                var selected = new ArrayList<String>(indices.length);
                int seen = 0;
                for (int index : indices) {
                    if (index < 0 || index >= available.size() || (seen & (1 << index)) != 0) throw invalid();
                    seen |= 1 << index;
                    selected.add(available.get(index));
                }
                tags.put(key, writeNames(selected));
            }
            row.put("tags", tags);
        }
        return packet;
    }

    static Map<String, List<String>> presets(CompoundTag packet) {
        var tags = new HashMap<String, List<String>>();
        for (var raw : compounds(packet, "scopes", MAX_SCOPES)) {
            var scope = (CompoundTag) raw;
            var id = text(scope, "id", LiveLineNetwork.MAX_LINE_ID_LENGTH);
            if (tags.put(id, names(scope, "tags")) != null) throw invalid();
        }
        return tags;
    }

    static void validate(CompoundTag tag) {
        var authority = authority(tag);
        var scope = text(tag, "scope", LiveLineNetwork.MAX_LINE_ID_LENGTH);
        var active = text(tag, "line", LiveLineNetwork.MAX_LINE_ID_LENGTH);
        var dimension = text(tag, "dimension", MAX_RESOURCE);
        var rebind = text(tag, "rebind", 36);
        var filter = RegistrarConfig.Filter.valueOf(text(tag, "filter", 8));
        var value = text(tag, "filterValue", LiveLineNetwork.LineSelection.MAX_NAME_LENGTH);
        if ((filter == RegistrarConfig.Filter.ARRAY || filter == RegistrarConfig.Filter.TAG) != !value.isEmpty()
                || !value.isEmpty() && !validName(value)) throw invalid();
        bool(tag, "delete");
        bool(tag, "highlight");
        var selectedTags = names(tag, "selectedTags");
        int array = number(tag, "array", -1, Integer.MAX_VALUE - 1);
        var scopes = compounds(tag, "scopes", MAX_SCOPES);
        var devices = compounds(tag, "devices");
        if (scopes.isEmpty()) {
            if (!scope.isEmpty() || !active.isEmpty() || !dimension.isEmpty() || !devices.isEmpty()
                    || !selectedTags.isEmpty() || array != -1 || !rebind.isEmpty() || authority != null) throw invalid();
            return;
        }
        resource(dimension);
        var scopeIds = new HashSet<String>();
        for (var element : scopes) {
            var row = (CompoundTag) element;
            var id = text(row, "id", LiveLineNetwork.MAX_LINE_ID_LENGTH);
            if (!validScope(id) || !scopeIds.add(id) || !validName(text(row, "name", 32))) throw invalid();
            int color = number(row, "color", 0, 0xFFFFFF);
            if (GLOBAL.equals(id) && color != 0xFFFFFF) throw invalid();
            var tags = names(row, "tags");
            var arrays = compounds(row, "arrays", GLOBAL.equals(id) ? 0 : MAX_ARRAYS);
            var arrayIds = new HashSet<Integer>();
            for (var raw : arrays) {
                var spec = (CompoundTag) raw;
                if (!arrayIds.add(number(spec, "id", 0, Integer.MAX_VALUE - 1))
                        || !validName(text(spec, "name", 32))) throw invalid();
            }
            if (id.equals(scope) && (!tags.containsAll(selectedTags) || array >= 0 && !arrayIds.contains(array))) throw invalid();
        }
        if (!scopeIds.contains(scope) || !scopeIds.contains(active) || GLOBAL.equals(active) || !scopeIds.contains(GLOBAL)) throw invalid();
        var ids = new HashSet<UUID>();
        var positions = new HashSet<Long>();
        for (var element : devices) {
            var row = (CompoundTag) element;
            if (!ids.add(uuid(text(row, "id", 36))) || !dimension.equals(text(row, "dimension", MAX_RESOURCE))
                    || !row.contains("pos", Tag.TAG_LONG) || !validPosition(BlockPos.of(row.getLong("pos")))) throw invalid();
            var owner = text(row, "scope", LiveLineNetwork.MAX_LINE_ID_LENGTH);
            var front = Direction.byName(text(row, "front", 5));
            var status = text(row, "status", 6);
            if (!scopeIds.contains(owner) || front == null || !front.getAxis().isHorizontal()
                    || (!"LOST".equals(status) && (!"ACTIVE".equals(status) || !positions.add(row.getLong("pos"))))) throw invalid();
            resource(text(row, "block", MAX_RESOURCE));
            RegistrarPorts.fromBytes(row.getByteArray("ports"));
            if (!(row.get("tags") instanceof CompoundTag tags) || tags.size() > MAX_SCOPES) throw invalid();
            int count = 0;
            for (var id : tags.getAllKeys()) {
                if (!scopeIds.contains(id) || !GLOBAL.equals(owner) && !owner.equals(id)) throw invalid();
                count += names(tags, id).size();
            }
            if (count > MAX_DEVICE_TAGS) throw invalid();
            var lines = new HashSet<String>();
            for (var ref : compounds(row, "refs", MAX_SCOPES - 1)) {
                var binding = (CompoundTag) ref;
                var line = text(binding, "line", LiveLineNetwork.MAX_LINE_ID_LENGTH);
                if (!scopeIds.contains(line) || GLOBAL.equals(line) || !lines.add(line)
                        || !GLOBAL.equals(owner) && !owner.equals(line)) throw invalid();
                number(binding, "node", 0, Integer.MAX_VALUE);
                number(binding, "member", 0, NodePolicy.MAX_MEMBER_ID);
                number(binding, "array", -1, Integer.MAX_VALUE - 1);
            }
        }
        if (!rebind.isEmpty() && !ids.contains(uuid(rebind))) throw invalid();
    }

    static UUID uuid(String text) {
        var id = UUID.fromString(text);
        if (!id.toString().equals(text)) throw invalid();
        return id;
    }

    private static void resource(String text) {
        var id = ResourceLocation.tryParse(text);
        if (!validResource(id) || !id.toString().equals(text)) throw invalid();
    }

    private static ListTag compounds(CompoundTag parent, String key, int max) {
        var list = compounds(parent, key);
        if (list.size() > max) throw invalid();
        return list;
    }

    private static ListTag compounds(CompoundTag parent, String key) {
        if (!(parent.get(key) instanceof ListTag list)
                || !list.isEmpty() && list.getElementType() != Tag.TAG_COMPOUND) throw invalid();
        return list;
    }

    private static List<String> names(CompoundTag parent, String key) {
        if (!(parent.get(key) instanceof ListTag list) || list.size() > MAX_TAGS
                || !list.isEmpty() && list.getElementType() != Tag.TAG_STRING) throw invalid();
        var names = readNames(parent, key);
        if (names.size() != list.size()) throw invalid();
        return names;
    }

    private static String text(CompoundTag tag, String key, int max) {
        var value = tag.getString(key);
        if (!tag.contains(key, Tag.TAG_STRING) || value.length() > max) throw invalid();
        return value;
    }

    private static int number(CompoundTag tag, String key, int min, int max) {
        int value = tag.getInt(key);
        if (!tag.contains(key, Tag.TAG_INT) || value < min || value > max) throw invalid();
        return value;
    }

    private static void bool(CompoundTag tag, String key) {
        int value = tag.getByte(key);
        if (!tag.contains(key, Tag.TAG_BYTE) || value < 0 || value > 1) throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid registrar snapshot");
    }
}
