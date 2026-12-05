package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Device;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.capabilities.BlockCapability;
import net.neoforged.neoforge.capabilities.BlockCapabilityCache;
import net.neoforged.neoforge.event.TagsUpdatedEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.registries.NeoForgeRegistries;
import net.neoforged.neoforge.registries.RegisterEvent;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.UUID;

/** World-owned runtime cache. Callers must authorize the binding before opening a port. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class DagCapabilityCache {
    private static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "dag_capability_cache");
    private static final AttachmentType<DagCapabilityCache> TYPE = AttachmentType.builder(DagCapabilityCache::new).build();
    private static final int MAX_PORTS = 512, MISSING_RECHECK_TICKS = 20;

    private final LinkedHashMap<Key, Entry<?>> ports = new LinkedHashMap<>(16, 0.75f, true);

    private DagCapabilityCache() {}

    @SubscribeEvent
    public static void register(RegisterEvent event) {
        event.register(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, ID, () -> TYPE);
    }

    @SubscribeEvent
    public static void unload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var cache = level.removeData(TYPE);
            if (cache == null) return;
            cache.ports.values().forEach(Entry::retire);
            cache.ports.clear();
        }
    }

    @SubscribeEvent
    public static void tagsUpdated(TagsUpdatedEvent event) {
        if (event.getUpdateCause() == TagsUpdatedEvent.UpdateCause.SERVER_DATA_LOAD) {
            NegativeItemSlotHints.invalidateTags();
        }
    }

    /** Opaque, revocable token; retaining it never retains the capability or its world. */
    static final class Generation {
        boolean current = true;
    }

    private record Key(int graphIdentity, UUID controllerId, BlockPos pos, Direction side, BlockCapability<?, Direction> type) {}

    private static final class Entry<T> {
        final WeakReference<DagLineState> graph;
        final Device binding;
        final BlockCapabilityCache<T, Direction> cache;
        Generation generation;
        boolean active = true, missing;
        long missingSince;

        Entry(ServerLevel level, DagLineState dag, Device binding, Direction side, BlockCapability<T, Direction> type) {
            this.graph = new WeakReference<>(dag);
            this.binding = binding;
            this.cache = BlockCapabilityCache.create(type, level, binding.pos(), side,
                    this::isListening, this::invalidate);
        }

        private boolean isListening() {
            if (active && graph.get() != null) return true;
            retire();
            return false;
        }

        private void invalidate() {
            if (generation != null) generation.current = false;
            generation = null;
            missing = false;
        }

        void retire() {
            active = false;
            invalidate();
        }

        T get(long tick, DagEndpointWork.Meter meter) {
            // NeoForge only calls the capability provider on an initial lookup or after invalidation.
            var value = meter == null || generation != null || missing ? cache.getCapability() : meter.resolve(cache::getCapability);
            if (value != null) {
                if (generation == null) generation = new Generation();
                missing = false;
            } else if (!missing) {
                missing = true;
                missingSince = tick;
            }
            return value;
        }
    }

    @SuppressWarnings("unchecked") // A key includes the exact capability object whose type parameter created its entry.
    private <T> Entry<T> entry(ProbeScope scope, DagLineState dag, Device binding, Direction side,
                               BlockCapability<T, Direction> type, long tick) {
        var key = new Key(System.identityHashCode(dag), scope.hostId(), binding.pos(), side, type);
        var entry = (Entry<T>) ports.get(key);
        if (entry != null && entry.graph.get() == dag && entry.binding == binding && (!entry.missing
                || tick >= entry.missingSince && tick - entry.missingSince < MISSING_RECHECK_TICKS)) return entry;
        if (entry != null) entry.retire();
        // Revisit an absent capability even if the provider forgot to send an opening notification.
        entry = new Entry<>(scope.level(), dag, binding, side, type);
        ports.put(key, entry);
        if (ports.size() > MAX_PORTS) ports.pollFirstEntry().getValue().retire();
        return entry;
    }

    /** A single authorized, sided port resolution; never retained past the caller's probe. */
    static final class Probe {
        private final ProbeScope scope;
        private final DagLineState dag;
        private final Device binding;
        private final Direction side;
        private Generation generation;

        Probe(ProbeScope scope, DagLineState dag, Device binding, Direction side) {
            this.scope = scope;
            this.dag = dag;
            this.binding = binding;
            this.side = side;
        }

        <T> T get(BlockCapability<T, Direction> capability) {
            return get(capability, null);
        }

        <T> T get(BlockCapability<T, Direction> capability, DagEndpointWork.Meter meter) {
            var level = scope.level();
            // Blueprint/editor probes can use unpublished bindings; do not retain their handles.
            if (dag == null || scope.replacedLine != null) {
                return meter == null ? level.getCapability(capability, binding.pos(), side)
                        : meter.resolve(() -> level.getCapability(capability, binding.pos(), side));
            }
            long tick = level.getGameTime();
            var entry = level.getData(TYPE).entry(scope, dag, binding, side, capability, tick);
            var value = entry.get(tick, meter);
            generation = entry.generation;
            if (meter != null) meter.track(generation);
            return value;
        }

        Generation generation() { return generation; }
    }
}
