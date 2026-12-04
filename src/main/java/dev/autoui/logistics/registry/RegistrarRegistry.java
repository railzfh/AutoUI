package dev.autoui.logistics.registry;

import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.dag.DagGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Dimension-local reservations and fair world checks; only the owner can read or edit their library. */
public final class RegistrarRegistry {
    public static final String GLOBAL = "GLOBAL";
    public static final int MAX_DEVICES = 512, MAX_TAGS = 12, MAX_DEVICE_TAGS = 20, MAX_ARRAYS = 16,
            MAX_SCOPES = 9, MAX_RESOURCE = 256;
    static final int MAX_NODES = DagGraph.MAX_NODES;

    private final Map<BlockPos, Located> positions = new LinkedHashMap<>();
    private final Map<UUID, Library> ids = new LinkedHashMap<>();
    private final LinkedHashSet<BlockPos> active = new LinkedHashSet<>();

    public record Located(Library library, Device device) {}
    public record Ref(String line, int node, int member, int array) {}

    public record Device(UUID id, String scope, BlockPos pos, Direction front, ResourceLocation block,
                         boolean lost, Map<String, List<String>> tags) {
        public Device {
            if (id == null || !validScope(scope) || !validPosition(pos) || front == null || !front.getAxis().isHorizontal()
                    || !validResource(block) || tags.size() > MAX_SCOPES) {
                throw new IllegalArgumentException("Invalid registrar device");
            }
            pos = pos.immutable();
            var copy = new LinkedHashMap<String, List<String>>();
            tags.forEach((key, names) -> {
                if ((!GLOBAL.equals(scope) && !scope.equals(key)) || !validScope(key)
                        || names.size() > MAX_TAGS || names.stream().anyMatch(name -> !validName(name))) {
                    throw new IllegalArgumentException("Invalid device tags");
                }
                if (!names.isEmpty()) copy.put(key, List.copyOf(new LinkedHashSet<>(names)));
            });
            if (copy.values().stream().mapToInt(List::size).sum() > MAX_DEVICE_TAGS) {
                throw new IllegalArgumentException("limit");
            }
            tags = Collections.unmodifiableMap(copy);
        }

        public boolean shared() { return GLOBAL.equals(scope); }

        public Device withBinding(BlockPos where, Direction facing, boolean missing) {
            return new Device(id, scope, where, facing, block, missing, tags);
        }

        public Device withTags(String scope, List<String> assigned) {
            var next = new LinkedHashMap<>(tags);
            if (assigned.isEmpty()) next.remove(scope);
            else next.put(scope, assigned);
            return new Device(id, this.scope, pos, front, block, lost, next);
        }
    }

    public Library library(UUID owner) { return new Library(owner); }
    public Located at(BlockPos pos) { return positions.get(pos); }
    public boolean hasDevice(UUID id) { return ids.containsKey(id); }
    public int activeCount() { return active.size(); }

    public Located nextActive() {
        if (active.isEmpty()) return null;
        var first = active.removeFirst();
        active.addLast(first);
        return positions.get(first);
    }

    public static boolean visibleIn(Device device, String scope, List<Ref> refs) {
        return device.scope().equals(scope) || device.shared() && refs.stream().anyMatch(ref -> ref.line().equals(scope));
    }

    public final class Library {
        private final UUID owner;
        private final Map<UUID, Device> devices = new LinkedHashMap<>();
        private final Map<String, RegistrarScope> scopes = new LinkedHashMap<>();
        private final RegistrarConfig config = new RegistrarConfig();
        private long revision;

        private Library(UUID owner) { this.owner = Objects.requireNonNull(owner); }

        public UUID owner() { return owner; }
        public RegistrarConfig config() { return config; }
        public long revision() { return revision; }
        public void touch() { revision++; }
        public Device device(UUID id) { return devices.get(id); }
        public Collection<Device> devices() { return Collections.unmodifiableCollection(devices.values()); }

        public RegistrarScope scope(String id) {
            if (!validScope(id) || !scopes.containsKey(id) && scopes.size() >= MAX_SCOPES) {
                throw new IllegalArgumentException("Invalid registrar scope");
            }
            return scopes.computeIfAbsent(id, key -> new RegistrarScope(GLOBAL.equals(key)));
        }

        public String rejection(Device next) {
            var old = device(next.id());
            var at = positions.get(next.pos());
            if (old != null && (!old.scope().equals(next.scope()) || !old.block().equals(next.block()))) return "invalid";
            if (ids.containsKey(next.id()) && ids.get(next.id()) != this
                    || at != null && (at.library() != this || !next.id().equals(at.device().id()))) return "occupied";
            if (old == null && devices.size() >= MAX_DEVICES) return "limit";
            for (var tag : next.tags().entrySet()) {
                var scope = scopes.get(tag.getKey());
                if (scope == null || !scope.tags().containsAll(tag.getValue())) return "invalid";
            }
            return null;
        }

        public void put(Device next) {
            var rejection = rejection(next);
            if (rejection != null) throw new IllegalArgumentException(rejection);
            var old = devices.put(next.id(), next);
            if (old != null && !old.pos().equals(next.pos())) removePosition(old.pos());
            positions.put(next.pos(), new Located(this, next));
            if (next.lost()) active.remove(next.pos());
            else active.add(next.pos());
            ids.put(next.id(), this);
            if (!next.equals(old)) touch();
        }

        public void remove(UUID id) {
            var old = devices.remove(id);
            if (old == null) return;
            ids.remove(id);
            removePosition(old.pos());
            config.forgetDevice(id);
            touch();
        }

        public void deleteTag(String scope, String tag) {
            if (!scope(scope).deleteTag(tag)) throw new IllegalArgumentException("Unknown tag");
            for (var device : List.copyOf(devices.values())) {
                var previous = device.tags().get(scope);
                if (previous != null && previous.contains(tag)) {
                    put(device.withTags(scope, previous.stream().filter(name -> !name.equals(tag)).toList()));
                }
            }
            config.forgetTag(scope, tag);
            touch();
        }

        public void removeLine(String line) {
            for (var device : List.copyOf(devices.values())) {
                if (device.scope().equals(line)) remove(device.id());
                else if (device.tags().containsKey(line)) put(device.withTags(line, List.of()));
            }
            scopes.remove(line);
            config.forgetLine(line);
            touch();
        }

        public CompoundTag save() {
            var tag = new CompoundTag();
            var savedScopes = new CompoundTag();
            scopes.forEach((key, value) -> savedScopes.put(key, value.save()));
            tag.put("scopes", savedScopes);
            var savedDevices = new ListTag();
            for (var device : devices.values()) {
                var row = new CompoundTag();
                row.putUUID("id", device.id());
                row.putString("scope", device.scope());
                row.putLong("pos", device.pos().asLong());
                row.putString("front", device.front().getName());
                row.putString("block", device.block().toString());
                row.putBoolean("lost", device.lost());
                row.put("tags", writeTags(device.tags()));
                savedDevices.add(row);
            }
            tag.put("devices", savedDevices);
            tag.put("config", config.save());
            return tag;
        }

        public void load(CompoundTag tag, Set<String> lines) {
            var allowed = new LinkedHashSet<>(lines);
            allowed.add(GLOBAL);
            var savedScopes = tag.getCompound("scopes");
            for (var scope : allowed) {
                if (savedScopes.contains(scope, Tag.TAG_COMPOUND)) scope(scope).load(savedScopes.getCompound(scope));
            }
            var savedDevices = tag.getList("devices", Tag.TAG_COMPOUND);
            for (int i = 0; i < Math.min(MAX_DEVICES, savedDevices.size()); i++) {
                var row = savedDevices.getCompound(i);
                var scope = row.getString("scope");
                if (!allowed.contains(scope) || !row.hasUUID("id") || !row.contains("pos", Tag.TAG_LONG)) continue;
                var id = row.getUUID("id");
                if (ids.containsKey(id)) continue;
                var savedTags = row.getCompound("tags");
                var tags = new LinkedHashMap<String, List<String>>();
                for (var key : allowed) {
                    var spec = scopes.get(key);
                    if (spec != null && (GLOBAL.equals(scope) || scope.equals(key))) {
                        var names = readNames(savedTags, key).stream().filter(spec.tags()::contains).toList();
                        if (!names.isEmpty()) tags.put(key, names);
                    }
                }
                try {
                    put(new Device(id, scope, BlockPos.of(row.getLong("pos")), Direction.byName(row.getString("front")),
                            ResourceLocation.tryParse(row.getString("block")), row.getBoolean("lost"), tags));
                } catch (IllegalArgumentException invalid) {
                    // An invalid record cannot claim a world position or authorize graph writes.
                }
            }
            config.load(tag.getCompound("config"), allowed);
        }
    }

    private void removePosition(BlockPos pos) {
        positions.remove(pos);
        active.remove(pos);
    }

    static CompoundTag writeTags(Map<String, List<String>> tags) {
        var data = new CompoundTag();
        tags.forEach((scope, names) -> data.put(scope, writeNames(names)));
        return data;
    }

    static ListTag writeNames(Collection<String> names) {
        var list = new ListTag();
        for (var name : names) list.add(StringTag.valueOf(name));
        return list;
    }

    static List<String> readNames(CompoundTag tag, String field) {
        var list = tag.getList(field, Tag.TAG_STRING);
        var names = new LinkedHashSet<String>();
        for (int i = 0; i < Math.min(MAX_TAGS, list.size()); i++) {
            var name = list.getString(i);
            if (validName(name)) names.add(name);
        }
        return List.copyOf(names);
    }

    public static boolean validName(String name) {
        return name != null && LiveLineNetwork.LineSelection.validateDraft(name) == LiveLineNetwork.LineSelection.NameValidity.VALID
                && name.equals(LiveLineNetwork.LineSelection.cleanName(name));
    }

    public static boolean validScope(String scope) { return GLOBAL.equals(scope) || LiveLineNetwork.validLineId(scope); }

    static boolean validResource(ResourceLocation id) {
        return id != null && !id.getNamespace().isEmpty() && !id.getPath().isEmpty() && id.toString().length() <= MAX_RESOURCE;
    }

    static boolean validPosition(BlockPos pos) {
        return pos != null && pos.equals(BlockPos.of(pos.asLong())) && Math.abs(pos.getX()) < 30_000_000
                && Math.abs(pos.getZ()) < 30_000_000;
    }
}
