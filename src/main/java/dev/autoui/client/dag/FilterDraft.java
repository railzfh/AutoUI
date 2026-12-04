package dev.autoui.client.dag;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilter.ComponentMode;
import dev.autoui.logistics.dag.EdgeFilter.Mode;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.InventoryFilterSample.Sample;
import dev.autoui.logistics.media.InventoryFilterSample.Source;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

final class FilterDraft {
    private final EdgeFilter original;
    private final MediaType media;
    private final boolean legacyFingerprint;
    private final List<String> selectors;
    private Mode mode;
    private ComponentMode components;
    private Source source;
    private DataComponentPatch sampledPatch;

    FilterDraft(MediaType media, EdgeFilter original, List<String> legacy) {
        this.media = media;
        this.original = original;
        selectors = new ArrayList<>(original.selection().selectors());
        mode = original.selection().mode();
        components = original.selection().components();
        boolean fingerprint = false;
        for (var rule : legacy) {
            int hash = rule.indexOf('#');
            if (media == MediaType.FLUID && hash > 0) {
                fingerprint = true;
                rule = rule.substring(0, hash);
            }
            add(rule);
        }
        legacyFingerprint = fingerprint;
        if (legacyFingerprint) components = ComponentMode.EXACT_COMPONENTS;
    }

    List<String> selectors() { return List.copyOf(selectors); }
    Mode mode() { return mode; }
    boolean exact() { return components == ComponentMode.EXACT_COMPONENTS; }
    boolean needsLegacyConfirmation() { return legacyFingerprint; }

    boolean canFlipMode() { return selectors.stream().noneMatch(FilterDraft::veto); }

    void flipMode() {
        if (canFlipMode()) mode = mode == Mode.ALLOWLIST ? Mode.DENYLIST : Mode.ALLOWLIST;
    }

    void flipComponents() {
        if (media == MediaType.ITEM || media == MediaType.FLUID) {
            components = exact() ? ComponentMode.IGNORE_COMPONENTS : ComponentMode.EXACT_COMPONENTS;
        }
    }

    boolean canAdd(String selector) {
        if (selector == null || selector.isEmpty() || selectors.size() >= DagGraph.MAX_ALLOW
                || selectors.contains(selector)) return false;
        var proposed = new ArrayList<>(selectors);
        proposed.add(selector);
        try {
            new Selection(mode, ComponentMode.IGNORE_COMPONENTS, proposed);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    boolean add(String selector) {
        return canAdd(selector) && selectors.add(selector);
    }

    String addNamespace(ResourceLocation id) {
        String selector = namespaceSelector(id);
        return selectors.contains(selector) || add(selector) ? null : addFailure();
    }

    String addSample(Sample sample, int slot, boolean namespace, HolderLookup.Provider registries) {
        String selector = namespace ? namespaceSelector(sample.id()) : sample.id().toString();
        boolean existing = selectors.contains(selector);
        if (!existing && !canAdd(selector)) return addFailure();
        if (media != MediaType.CHEMICAL) {
            try {
                var reference = sample.reference(slot, registries);
                if (!reference.validFor(media)) throw new IllegalArgumentException("Invalid inventory filter sample");
                capture(reference, sample.components());
            } catch (IllegalArgumentException invalid) {
                if (exact()) return "filter_invalid";
            }
        }
        if (!existing) selectors.add(selector);
        return null;
    }

    private String addFailure() { return selectors.size() == DagGraph.MAX_ALLOW ? "filter_full" : "filter_invalid"; }

    private static String namespaceSelector(ResourceLocation id) { return "@" + id.getNamespace(); }

    void remove(String selector) { selectors.remove(selector); }

    void capture(Source source, DataComponentPatch patch) {
        this.source = source;
        this.sampledPatch = patch;
    }

    void resetSample() {
        source = null;
        sampledPatch = null;
    }

    Source source() { return exact() && !selectors.isEmpty() ? source : null; }
    boolean hasSample() { return source != null || original.selection().isExact(); }
    boolean needsPositiveSelector() { return !selectors.isEmpty() && selectors.stream().allMatch(FilterDraft::veto); }
    boolean ready() { return !needsPositiveSelector() && (selectors.isEmpty() || !exact() || hasSample()); }

    private static boolean veto(String selector) { return selector.startsWith("!@"); }

    DataComponentPatch preview() {
        if (!exact()) return DataComponentPatch.EMPTY;
        return sampledPatch == null ? original.componentPatch() : sampledPatch;
    }

    Selection selection() {
        return selectors.isEmpty() ? Selection.EMPTY : new Selection(mode, components, selectors);
    }
}
