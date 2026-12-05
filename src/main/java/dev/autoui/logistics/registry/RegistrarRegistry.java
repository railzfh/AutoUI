package dev.autoui.logistics.registry;

import com.mojang.logging.LogUtils;
import dev.autoui.logistics.LiveLineNetwork;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Controller-local reservations with a dimension-local index for physical world observations. */
public final class RegistrarRegistry {
    public static final String GLOBAL = "GLOBAL";
    public static final int MAX_TAGS = 12, MAX_DEVICE_TAGS = 20, MAX_ARRAYS = 16,
            MAX_SCOPES = 9, MAX_RESOURCE = 256;
    private static final int MAX_DEVICE_LIST_BYTES = 8 * 1024 * 1024, LIST_HEADER_BYTES = 1 + Integer.BYTES;

    private final Map<BlockPos, Map<UUID, Located>> positions = new LinkedHashMap<>();
    private final Map<UUID, Library> ids = new LinkedHashMap<>();
    private final LinkedHashSet<Reservation> active = new LinkedHashSet<>();

    private record Reservation(UUID controllerId, BlockPos pos) {}
    public record Located(Library library, Device device) {}
    public record Ref(String line, int node, int member, int array) {}

    public static final class StorageLimitExceeded extends IllegalArgumentException {
        private StorageLimitExceeded() { super("registry_storage_limit"); }
    }

    public record Device(UUID id, String scope, BlockPos pos, Direction front, ResourceLocation block,
                         boolean lost, Map<String, List<String>> tags, Map<String, RegistrarPorts> drafts) {
        public Device(UUID id, String scope, BlockPos pos, Direction front, ResourceLocation block,
                      boolean lost, Map<String, List<String>> tags) {
            this(id, scope, pos, front, block, lost, tags, Map.of());
        }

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
            if (drafts.size() >= MAX_SCOPES || drafts.keySet().stream().anyMatch(key ->
                    !LiveLineNetwork.validLineId(key) || !GLOBAL.equals(scope) && !scope.equals(key))) {
                throw new IllegalArgumentException("Invalid port draft scope");
            }
            drafts = Map.copyOf(drafts);
        }

        public boolean shared() { return GLOBAL.equals(scope); }

        public RegistrarPorts ports(String line) { return drafts.getOrDefault(line, RegistrarPorts.EMPTY); }

        public Device withPorts(String line, RegistrarPorts ports) {
            var next = new LinkedHashMap<>(drafts);
            if (RegistrarPorts.EMPTY.equals(ports)) next.remove(line);
            else next.put(line, ports);
            return new Device(id, scope, pos, front, block, lost, tags, next);
        }

        public Device withBinding(BlockPos where, Direction facing, boolean missing) {
            return new Device(id, scope, where, facing, block, missing, tags, drafts);
        }

        public Device withTags(String scope, List<String> assigned) {
            var next = new LinkedHashMap<>(tags);
            if (assigned.isEmpty()) next.remove(scope);
            else next.put(scope, assigned);
            return new Device(id, this.scope, pos, front, block, lost, next, drafts);
        }
    }

    public Library library(UUID controllerId) { return new Library(controllerId); }

    public List<Located> registrationsAt(BlockPos pos) {
        var registrations = positions.get(pos);
        return registrations == null ? List.of() : List.copyOf(registrations.values());
    }

    @Deprecated
    public Located at(BlockPos pos) {
        var registrations = positions.get(pos);
        return registrations == null || registrations.size() != 1 ? null : registrations.values().iterator().next();
    }

    public boolean hasDevice(UUID id) { return ids.containsKey(id); }
    public int activeCount() { return active.size(); }

    public Located nextActive() {
        if (active.isEmpty()) return null;
        var first = active.removeFirst();
        active.addLast(first);
        return positions.get(first.pos()).get(first.controllerId());
    }

    public static boolean visibleIn(Device device, String scope, List<Ref> refs) {
        return device.scope().equals(scope) || device.shared() && refs.stream().anyMatch(ref -> ref.line().equals(scope));
    }

    public final class Library {
        private final UUID controllerId;
        private final Map<UUID, Device> devices = new LinkedHashMap<>();
        private final Map<String, RegistrarScope> scopes = new LinkedHashMap<>();
        private final RegistrarConfig config = new RegistrarConfig();
        private long deviceBytes = LIST_HEADER_BYTES;
        private CompoundTag quarantined;
        private long revision;
        private boolean destroyed;

        private Library(UUID controllerId) { this.controllerId = Objects.requireNonNull(controllerId); }

        public UUID controllerId() { return controllerId; }
        @Deprecated public UUID owner() { return controllerId; }
        public RegistrarConfig config() { return config; }
        public long revision() { return revision; }
        public void touch() { revision++; }
        public Device device(UUID id) { return devices.get(id); }
        public Collection<Device> devices() { return Collections.unmodifiableCollection(devices.values()); }
        public boolean storageAvailable() { return !destroyed && quarantined == null; }

        public Located at(BlockPos pos) {
            var registrations = positions.get(pos);
            var located = registrations == null ? null : registrations.get(controllerId);
            return located != null && located.library() == this ? located : null;
        }

        public RegistrarScope scope(String id) {
            if (!validScope(id) || !scopes.containsKey(id) && scopes.size() >= MAX_SCOPES) {
                throw new IllegalArgumentException("Invalid registrar scope");
            }
            return scopes.computeIfAbsent(id, key -> new RegistrarScope(GLOBAL.equals(key)));
        }

        public String rejection(Device next) {
            if (!storageAvailable()) return "registry_storage_limit";
            var reason = bindingRejection(next);
            if (reason != null) return reason;
            return deviceBytes + sizeChange(next) > MAX_DEVICE_LIST_BYTES ? "registry_storage_limit" : null;
        }

        private String bindingRejection(Device next) {
            var old = device(next.id());
            var registrations = next.lost() ? null : positions.get(next.pos());
            var at = registrations == null ? null : registrations.get(controllerId);
            if (old != null && !old.block().equals(next.block())) return "invalid";
            if (ids.containsKey(next.id()) && ids.get(next.id()) != this
                    || at != null && (at.library() != this || !next.id().equals(at.device().id()))) return "occupied";
            for (var tag : next.tags().entrySet()) {
                var scope = scopes.get(tag.getKey());
                if (scope == null || !scope.tags().containsAll(tag.getValue())) return "invalid";
            }
            return null;
        }

        public void put(Device next) {
            if (!storageAvailable()) throw new StorageLimitExceeded();
            var rejection = bindingRejection(next);
            if (rejection != null) throw new IllegalArgumentException(rejection);
            var bytes = deviceBytes + sizeChange(next);
            if (bytes > MAX_DEVICE_LIST_BYTES) throw new StorageLimitExceeded();
            index(next);
            deviceBytes = bytes;
        }

        public void validateWrites(Collection<Device> changes) { checkedSize(changes); }

        public void putAll(Collection<Device> changes) {
            long bytes = checkedSize(changes);
            changes.forEach(this::index);
            deviceBytes = bytes;
        }

        private long checkedSize(Collection<Device> changes) {
            if (!storageAvailable()) throw new StorageLimitExceeded();
            var seenIds = new HashSet<UUID>();
            var seenPositions = new HashSet<BlockPos>();
            long bytes = deviceBytes;
            for (var next : changes) {
                var rejection = bindingRejection(next);
                if (rejection != null) throw new IllegalArgumentException(rejection);
                if (!seenIds.add(next.id()) || !next.lost() && !seenPositions.add(next.pos())) {
                    throw new IllegalArgumentException("occupied");
                }
                bytes += sizeChange(next);
            }
            if (bytes > MAX_DEVICE_LIST_BYTES) throw new StorageLimitExceeded();
            return bytes;
        }

        private long sizeChange(Device next) {
            var old = device(next.id());
            if (next.equals(old)) return 0;
            return encodedBytes(writeDevice(next)) - (old == null ? 0 : encodedBytes(writeDevice(old)));
        }

        private void index(Device next) {
            var old = devices.put(next.id(), next);
            if (old != null && !old.lost() && (next.lost() || !old.pos().equals(next.pos()))) removePosition(old.pos());
            if (!next.lost()) {
                positions.computeIfAbsent(next.pos(), ignored -> new LinkedHashMap<>())
                        .put(controllerId, new Located(this, next));
                active.add(new Reservation(controllerId, next.pos()));
            }
            ids.put(next.id(), this);
            if (!next.equals(old)) touch();
        }

        public void remove(UUID id) {
            var old = devices.remove(id);
            if (old == null) return;
            deviceBytes -= encodedBytes(writeDevice(old));
            ids.remove(id);
            if (!old.lost()) removePosition(old.pos());
            config.forgetDevice(id);
            touch();
        }

        public void destroy() {
            if (destroyed) return;
            destroyed = true;
            for (var device : devices.values()) {
                ids.remove(device.id(), this);
                if (!device.lost()) removePosition(device.pos());
            }
            devices.clear();
            scopes.clear();
            quarantined = null;
            deviceBytes = LIST_HEADER_BYTES;
            touch();
        }

        private void removePosition(BlockPos pos) {
            var registrations = positions.get(pos);
            if (registrations == null || at(pos) == null) return;
            registrations.remove(controllerId);
            if (registrations.isEmpty()) positions.remove(pos);
            active.remove(new Reservation(controllerId, pos));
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
                else if (device.tags().containsKey(line) || device.drafts().containsKey(line)) {
                    put(device.withTags(line, List.of()).withPorts(line, RegistrarPorts.EMPTY));
                }
            }
            scopes.remove(line);
            config.forgetLine(line);
            touch();
        }

        public CompoundTag save() {
            if (quarantined != null) return quarantined;
            var tag = new CompoundTag();
            var savedScopes = new CompoundTag();
            scopes.forEach((key, value) -> savedScopes.put(key, value.save()));
            tag.put("scopes", savedScopes);
            var savedDevices = new ListTag();
            for (var device : devices.values()) savedDevices.add(writeDevice(device));
            tag.put("devices", savedDevices);
            tag.put("config", config.save());
            return tag;
        }

        public void load(CompoundTag tag, Set<String> lines) {
            if (!storageAvailable() || !devices.isEmpty() || !scopes.isEmpty()) {
                throw new IllegalStateException("Registrar storage is already initialized");
            }
            var savedDevices = tag.getList("devices", Tag.TAG_COMPOUND);
            try {
                encodedBytes(savedDevices);
            } catch (StorageLimitExceeded excessive) {
                quarantine(tag);
                return;
            }
            var allowed = new LinkedHashSet<>(lines);
            allowed.add(GLOBAL);
            var savedScopes = tag.getCompound("scopes");
            for (var scope : allowed) {
                if (savedScopes.contains(scope, Tag.TAG_COMPOUND)) scope(scope).load(savedScopes.getCompound(scope));
            }
            var loaded = new LinkedHashMap<UUID, Device>();
            var locations = new HashSet<BlockPos>();
            long bytes = LIST_HEADER_BYTES;
            for (var element : savedDevices) {
                var row = (CompoundTag) element;
                var scope = row.getString("scope");
                if (!allowed.contains(scope) || !row.hasUUID("id") || !row.contains("pos", Tag.TAG_LONG)) continue;
                var id = row.getUUID("id");
                if (ids.containsKey(id) || loaded.containsKey(id)) continue;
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
                    var drafts = new LinkedHashMap<String, RegistrarPorts>();
                    var savedDrafts = row.getCompound("drafts");
                    for (var key : lines) {
                        if ((GLOBAL.equals(scope) || scope.equals(key)) && savedDrafts.contains(key)) {
                            drafts.put(key, RegistrarPorts.fromBytes(savedDrafts.getByteArray(key)));
                        }
                    }
                    var device = new Device(id, scope, BlockPos.of(row.getLong("pos")), Direction.byName(row.getString("front")),
                            ResourceLocation.tryParse(row.getString("block")), row.getBoolean("lost"), tags, drafts);
                    if (bindingRejection(device) != null || !device.lost() && !locations.add(device.pos())) continue;
                    bytes += encodedBytes(writeDevice(device));
                    if (bytes > MAX_DEVICE_LIST_BYTES) {
                        quarantine(tag);
                        return;
                    }
                    loaded.put(id, device);
                } catch (IllegalArgumentException invalid) {
                    // An invalid record cannot claim a world position or authorize graph writes.
                }
            }
            loaded.values().forEach(this::index);
            deviceBytes = bytes;
            config.load(tag.getCompound("config"), allowed);
        }

        private void quarantine(CompoundTag original) {
            scopes.clear();
            quarantined = original;
            LogUtils.getLogger().warn("AutoUI registry for controller {} exceeds the saved device byte budget; preserving the original data",
                    controllerId);
        }
    }

    private static CompoundTag writeDevice(Device device) {
        var row = new CompoundTag();
        row.putUUID("id", device.id());
        row.putString("scope", device.scope());
        row.putLong("pos", device.pos().asLong());
        row.putString("front", device.front().getName());
        row.putString("block", device.block().toString());
        row.putBoolean("lost", device.lost());
        row.put("tags", writeTags(device.tags()));
        var drafts = new CompoundTag();
        device.drafts().forEach((line, ports) -> drafts.putByteArray(line, ports.bytes()));
        row.put("drafts", drafts);
        return row;
    }

    private static int encodedBytes(Tag tag) {
        var output = new DataOutputStream(new OutputStream() {
            private int bytes;
            private void account(int count) {
                if (count > MAX_DEVICE_LIST_BYTES - bytes) throw new StorageLimitExceeded();
                bytes += count;
            }
            @Override public void write(int value) { account(1); }
            @Override public void write(byte[] bytes, int offset, int length) { account(length); }
        });
        try {
            tag.write(output);
            return output.size();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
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
