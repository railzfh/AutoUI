package dev.autoui.logistics;

import dev.autoui.logistics.media.FluidIdentity;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;

import java.util.LinkedHashMap;

/** A v6 digest cannot supply the original patch. Resolve each new live patch under a separate budget. */
final class LegacyFluidFingerprints {
    private static final int MAX_PATCHES = 64, RESOLVE_INTERVAL_TICKS = 2;
    private static final String UNENCODABLE = "";

    private final LinkedHashMap<DataComponentPatch, String> hashes = new LinkedHashMap<>(16, 0.75f, true);
    private HolderLookup.Provider registryContext;
    private long nextResolveTick;

    /** Null means the route is not known, so neither the exact edge nor its fallback may claim the sample. */
    String resolve(DataComponentPatch patch, HolderLookup.Provider registries, long tick) {
        if (patch.isEmpty()) return FluidIdentity.componentHash(patch, registries);
        if (registries != registryContext) {
            hashes.clear();
            registryContext = registries;
        }
        // getComponentsPatch() supplies a copy-on-write snapshot, not the mutable stack or just its hash code.
        var known = hashes.get(patch);
        if (known != null) return known.isEmpty() ? null : known;
        if (tick < nextResolveTick) return null;
        nextResolveTick = tick + RESOLVE_INTERVAL_TICKS;
        try {
            known = FluidIdentity.componentHash(patch, registries);
        } catch (IllegalArgumentException unsavable) {
            known = UNENCODABLE;
        }
        if (hashes.size() == MAX_PATCHES) hashes.pollFirstEntry();
        hashes.put(patch, known);
        return known.isEmpty() ? null : known;
    }
}
