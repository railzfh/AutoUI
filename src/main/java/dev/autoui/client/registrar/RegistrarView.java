package dev.autoui.client.registrar;

import dev.autoui.client.highlight.HighlightTarget;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Read-only, authorized server data. No client action changes this view optimistically. */
record RegistrarView(String scope, String line, String dimension, Set<String> selectedTags, int array, String rebind,
                     boolean delete, boolean highlight, String filter, String filterValue, List<Scope> scopes, List<Device> devices) {
    static final String GLOBAL = "GLOBAL";
    private static final int WHITE = 0xFFFFFF;

    record Scope(String id, String name, int color, List<String> tags, List<ArrayChoice> arrays) {}
    record ArrayChoice(int id, String name) {}
    record Reference(String line, int node, int member, int array) {}
    record Device(String id, String scope, String dimension, BlockPos pos, String front, String block, String status,
                  Map<String, Set<String>> tags, List<Reference> refs) {
        boolean global() { return GLOBAL.equals(scope); }
        boolean lost() { return "LOST".equals(status); }
        boolean active() { return "ACTIVE".equals(status); }
        boolean referencedBy(String line) { return refs.stream().anyMatch(ref -> ref.line().equals(line)); }
    }

    static RegistrarView read(CompoundTag tag) {
        if (tag == null || !tag.contains("scopes", Tag.TAG_LIST)) return null;
        return new RegistrarView(tag.getString("scope"), tag.getString("line"), tag.getString("dimension"),
                Set.copyOf(strings(tag, "selectedTags")),
                tag.contains("array", Tag.TAG_INT) ? tag.getInt("array") : -1, tag.getString("rebind"),
                tag.getBoolean("delete"), tag.getBoolean("highlight"), tag.getString("filter"), tag.getString("filterValue"),
                compounds(tag, "scopes", RegistrarView::readScope), compounds(tag, "devices", RegistrarView::readDevice));
    }

    private static Scope readScope(CompoundTag tag) {
        var id = tag.getString("id");
        return new Scope(id, tag.getString("name"), GLOBAL.equals(id) ? WHITE : tag.getInt("color") & WHITE,
                strings(tag, "tags"), compounds(tag, "arrays", array -> new ArrayChoice(array.getInt("id"), array.getString("name"))));
    }

    private static Device readDevice(CompoundTag tag) {
        var byScope = tag.getCompound("tags");
        var tags = new HashMap<String, Set<String>>();
        byScope.getAllKeys().forEach(id -> tags.put(id, Set.copyOf(strings(byScope, id))));
        return new Device(tag.getString("id"), tag.getString("scope"), tag.getString("dimension"),
                tag.contains("pos", Tag.TAG_LONG) ? BlockPos.of(tag.getLong("pos")) : null,
                tag.getString("front"), tag.getString("block"), tag.getString("status"), Map.copyOf(tags),
                compounds(tag, "refs", ref -> new Reference(ref.getString("line"), ref.getInt("node"),
                        ref.getInt("member"), ref.getInt("array"))));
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

    Scope scope(String id) {
        return scopes.stream().filter(option -> option.id().equals(id)).findFirst().orElse(null);
    }

    List<Device> rebindChoices(String id) {
        return devices.stream().filter(Device::lost)
                .filter(device -> device.scope().equals(id) || device.global() && device.referencedBy(id)).toList();
    }

    Device binding(String line, int node, int member) {
        return devices.stream().filter(device -> device.refs().stream()
                .anyMatch(ref -> ref.line().equals(line) && ref.node() == node && ref.member() == member))
                .findFirst().orElse(null);
    }

    Map<Integer, String> arrayNames(String line) {
        var canvas = scope(line);
        if (canvas == null || canvas.arrays().isEmpty()) return Map.of();
        var names = new HashMap<Integer, String>();
        for (var array : canvas.arrays()) names.put(array.id(), array.name());
        var nodes = new HashMap<Integer, String>();
        for (var device : devices) {
            for (var ref : device.refs()) {
                var name = names.get(ref.array());
                if (name != null && line.equals(ref.line())) nodes.put(ref.node(), name);
            }
        }
        return Map.copyOf(nodes);
    }

    List<HighlightTarget> highlightTargets(String dimension, String currentLine) {
        if (!highlight) return List.of();
        return devices.stream().filter(device -> device.active() && device.pos() != null && dimension.equals(device.dimension()))
                .filter(device -> matches(device, currentLine))
                .map(device -> {
                    var owner = scope(device.scope());
                    var pos = device.pos();
                    int color = device.global() || owner == null ? WHITE : owner.color();
                    return new HighlightTarget(dimension, pos.getX(), pos.getY(), pos.getZ(),
                            HighlightTarget.Kind.MACHINE, device.block(), 0, color);
                }).toList();
    }

    private boolean matches(Device device, String currentLine) {
        return switch (filter) {
            case "ALL" -> true;
            case "CANVAS" -> currentLine != null && (device.scope().equals(currentLine) || device.referencedBy(currentLine));
            case "GLOBAL" -> device.global();
            case "ARRAY" -> device.refs().stream().anyMatch(ref -> ref.line().equals(scope)
                    && ref.array() >= 0 && Integer.toString(ref.array()).equals(filterValue));
            case "TAG" -> device.tags().getOrDefault(scope, Set.of()).contains(filterValue);
            default -> false;
        };
    }
}
