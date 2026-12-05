package dev.autoui.client.registrar;

import dev.autoui.client.highlight.WorldDeviceMark;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.registry.RelativeFace;
import dev.autoui.logistics.registry.RegistrarPorts;
import dev.autoui.logistics.registry.RegistrarSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

import static dev.autoui.client.registrar.RegistrarText.*;

/** Read-only, authorized server data. No client action changes this view optimistically. */
record RegistrarView(String scope, String line, String dimension, Set<String> selectedTags, int array, String rebind,
                     boolean delete, boolean highlight, String filter, String filterValue,
                     Map<String, Scope> scopeIndex, DeviceIndex index, RegistrarSnapshot.Authority authority) {
    static final String GLOBAL = "GLOBAL";
    private static final int WHITE = 0xFFFFFF;

    record Scope(String id, String name, int color, List<String> tags, List<ArrayChoice> arrays) {}
    record ArrayChoice(int id, String name) {}
    record Reference(String line, int node, int member, int array) {}
    record LostLocation(WorldDeviceMark mark, Component label) {}
    record Device(String id, String scope, String dimension, BlockPos pos, Direction front, ResourceLocation block,
                  boolean lost, Map<String, List<String>> tags, List<Reference> refs, RegistrarPorts ports) {
        boolean global() { return GLOBAL.equals(scope); }
        boolean active() { return !lost; }
        boolean inLibrary(String line) { return global() || scope.equals(line); }
        PortMode mode(MediaType media, RelativeFace face) { return PortMode.at(ports, media, face); }
        boolean referencedBy(String line) { return reference(line) != null; }
        Reference reference(String line) {
            for (var ref : refs) if (ref.line().equals(line)) return ref;
            return null;
        }
    }

    private record Position(String dimension, BlockPos pos) {}
    private record Node(String line, int node) {}

    private record DeviceIndex(Map<String, Device> ids, Map<Position, String> positions,
                               Map<Node, Map<Integer, String>> nodes) {
        static DeviceIndex of(List<Device> devices) {
            var ids = new LinkedHashMap<String, Device>();
            var positions = new HashMap<Position, String>();
            var nodes = new HashMap<Node, Map<Integer, String>>();
            for (var device : devices) {
                ids.put(device.id(), device);
                if (device.active()) positions.put(new Position(device.dimension(), device.pos()), device.id());
                for (var ref : device.refs()) {
                    // Slot zero is the primary. Keep it first for whole-node location.
                    nodes.computeIfAbsent(new Node(ref.line(), ref.node()), key -> new TreeMap<>())
                            .put(ref.member(), device.id());
                }
            }
            nodes.replaceAll((node, members) -> Collections.unmodifiableMap(members));
            return new DeviceIndex(Collections.unmodifiableMap(ids), Map.copyOf(positions), Map.copyOf(nodes));
        }

        Map<Integer, String> members(String line, int node) {
            return nodes.getOrDefault(new Node(line, node), Map.of());
        }
    }

    static RegistrarView read(CompoundTag tag) {
        if (tag == null) return null;
        var scopes = new LinkedHashMap<String, Scope>();
        for (var scope : compounds(tag, "scopes", RegistrarView::readScope)) scopes.put(scope.id(), scope);
        if (scopes.isEmpty()) return null;
        return new RegistrarView(tag.getString("scope"), tag.getString("line"), tag.getString("dimension"),
                Set.copyOf(strings(tag, "selectedTags")), tag.getInt("array"), tag.getString("rebind"),
                tag.getBoolean("delete"), tag.getBoolean("highlight"), tag.getString("filter"), tag.getString("filterValue"),
                Collections.unmodifiableMap(scopes), DeviceIndex.of(compounds(tag, "devices", RegistrarView::readDevice)),
                RegistrarSnapshot.authority(tag));
    }

    private static Scope readScope(CompoundTag tag) {
        var id = tag.getString("id");
        return new Scope(id, tag.getString("name"), GLOBAL.equals(id) ? WHITE : tag.getInt("color") & WHITE,
                strings(tag, "tags"), compounds(tag, "arrays", array -> new ArrayChoice(array.getInt("id"), array.getString("name"))));
    }

    private static Device readDevice(CompoundTag tag) {
        var byScope = tag.getCompound("tags");
        var tags = new HashMap<String, List<String>>();
        byScope.getAllKeys().forEach(id -> tags.put(id, strings(byScope, id)));
        return new Device(tag.getString("id"), tag.getString("scope"), tag.getString("dimension"),
                BlockPos.of(tag.getLong("pos")), Direction.byName(tag.getString("front")),
                ResourceLocation.parse(tag.getString("block")), "LOST".equals(tag.getString("status")), Map.copyOf(tags),
                compounds(tag, "refs", ref -> new Reference(ref.getString("line"), ref.getInt("node"),
                        ref.getInt("member"), ref.getInt("array"))), RegistrarPorts.fromBytes(tag.getByteArray("ports")));
    }

    private static List<String> strings(CompoundTag tag, String key) {
        var list = tag.getList(key, Tag.TAG_STRING);
        var strings = new ArrayList<String>(list.size());
        for (int i = 0; i < list.size(); i++) strings.add(list.getString(i));
        return List.copyOf(strings);
    }

    private static <T> List<T> compounds(CompoundTag tag, String key, Function<CompoundTag, T> parse) {
        var list = tag.getList(key, Tag.TAG_COMPOUND);
        var result = new ArrayList<T>(list.size());
        for (int i = 0; i < list.size(); i++) result.add(parse.apply(list.getCompound(i)));
        return List.copyOf(result);
    }

    Scope scope(String id) { return scopeIndex.get(id); }
    Collection<Scope> scopes() { return scopeIndex.values(); }
    Collection<Device> devices() { return index.ids().values(); }
    Device device(String id) { return index.ids().get(id); }

    List<Device> library(String line) {
        return devices().stream().filter(device -> device.inLibrary(line)).sorted(Comparator.comparing(Device::global)).toList();
    }

    List<Device> rebindChoices(String id) {
        return devices().stream().filter(Device::lost)
                .filter(device -> device.scope().equals(id) || device.global() && device.referencedBy(id)).toList();
    }

    Device binding(String line, int node, int member) {
        return device(index.members(line, node).get(member));
    }

    ArrayChoice array(String line, int id) {
        var canvas = scope(line);
        return canvas == null ? null : canvas.arrays().stream().filter(array -> array.id() == id).findFirst().orElse(null);
    }

    Map<Integer, String> arrayNames(String line) {
        var canvas = scope(line);
        if (canvas == null || canvas.arrays().isEmpty()) return Map.of();
        var names = new HashMap<Integer, String>();
        for (var array : canvas.arrays()) names.put(array.id(), array.name());
        var nodes = new HashMap<Integer, String>();
        for (var device : devices()) {
            var ref = device.reference(line);
            var name = ref == null ? null : names.get(ref.array());
            if (name != null) nodes.put(ref.node(), name);
        }
        return Map.copyOf(nodes);
    }

    List<WorldDeviceMark> worldMarks(String dimension, String currentLine) {
        return worldMarks(dimension, currentLine, null);
    }

    record Inspection(boolean enabled, String scope, String filter, String value) {}

    List<WorldDeviceMark> worldMarks(String dimension, String currentLine, Inspection local) {
        // Keep all authorized identities available for independent pins. The renderer checks held items.
        var inspection = local == null ? new Inspection(highlight, scope, filter, filterValue) : local;
        return devices().stream().filter(device -> dimension.equals(device.dimension()))
                .map(device -> mark(device, inspection.enabled() && matches(device, currentLine, inspection))).toList();
    }

    List<WorldDeviceMark> locateMarks(String line, int node, int member) {
        if (member == -1) {
            return index.members(line, node).values().stream().map(index.ids()::get)
                    .filter(device -> dimension.equals(device.dimension())).map(device -> mark(device, false)).toList();
        }
        var device = binding(line, node, member);
        return device == null || !dimension.equals(device.dimension()) ? List.of() : List.of(mark(device, false));
    }

    LostLocation locateLost(String id) {
        var device = device(id);
        if (device == null || !device.lost() || !dimension.equals(device.dimension())) return null;
        return new LostLocation(mark(device, false), ownedBy(scope(device.scope()), deviceName(device)));
    }

    private WorldDeviceMark mark(Device device, boolean inspection) {
        return new WorldDeviceMark(device.id(), device.dimension(), device.pos(), device.front(),
                scope(device.scope()).color(), device.lost(), inspection);
    }

    Device activeAt(String dimension, BlockPos pos, ResourceLocation block) {
        var device = index.ids().get(index.positions().get(new Position(dimension, pos)));
        return device != null && device.active() && device.block().equals(block) ? device : null;
    }

    RegistrarClient.HudDevice hudDevice(String dimension, BlockPos pos, ResourceLocation block, String currentLine) {
        var device = activeAt(dimension, pos, block);
        if (device == null) return null;
        var owner = scope(device.scope());
        var canvas = device.global() ? scope(currentLine) : owner;
        var ref = canvas == null ? null : device.reference(canvas.id());
        var ownTags = device.tags().getOrDefault(owner.id(), List.of());
        var tags = ownTags;
        var canvasTags = device.global() && ref != null ? device.tags().get(ref.line()) : null;
        if (canvasTags != null) {
            var visible = new LinkedHashSet<>(ownTags);
            visible.addAll(canvasTags);
            tags = List.copyOf(visible);
        }
        var name = ref == null ? null : canvas.arrays().stream().filter(array -> array.id() == ref.array())
                .map(ArrayChoice::name).findFirst().orElse(null);
        return new RegistrarClient.HudDevice(block, owner.name(), device.global(), owner.color(), tags, name);
    }

    private static boolean matches(Device device, String currentLine, Inspection inspection) {
        return switch (inspection.filter()) {
            case "ALL" -> true;
            case "CANVAS" -> currentLine != null && (device.scope().equals(currentLine) || device.referencedBy(currentLine));
            case "GLOBAL" -> device.global();
            case "ARRAY" -> {
                var ref = device.reference(inspection.scope());
                yield ref != null && ref.array() >= 0 && Integer.toString(ref.array()).equals(inspection.value());
            }
            case "TAG" -> device.tags().getOrDefault(inspection.scope(), List.of()).contains(inspection.value());
            default -> false;
        };
    }
}
