package dev.autoui.client.dag;

import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.EdgeFilter;
import dev.autoui.logistics.dag.EdgeFilter.ComponentMode;
import dev.autoui.logistics.dag.EdgeFilter.Mode;
import dev.autoui.logistics.dag.EdgeFilter.Selection;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.media.InventoryFilterSample.Source;
import net.minecraft.core.component.DataComponentPatch;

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

    void flipMode() { mode = mode == Mode.ALLOWLIST ? Mode.DENYLIST : Mode.ALLOWLIST; }

    void flipComponents() {
        if (media == MediaType.ITEM || media == MediaType.FLUID) {
            components = exact() ? ComponentMode.IGNORE_COMPONENTS : ComponentMode.EXACT_COMPONENTS;
        }
    }

    boolean canAdd(String selector) {
        if (selectors.size() >= DagGraph.MAX_ALLOW || selectors.contains(selector)) return false;
        try {
            new Selection(Mode.ALLOWLIST, ComponentMode.IGNORE_COMPONENTS, List.of(selector));
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    boolean add(String selector) {
        return canAdd(selector) && selectors.add(selector);
    }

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
    boolean ready() { return selectors.isEmpty() || !exact() || hasSample(); }

    DataComponentPatch preview() {
        if (!exact()) return DataComponentPatch.EMPTY;
        return sampledPatch == null ? original.componentPatch() : sampledPatch;
    }

    Selection selection() {
        return selectors.isEmpty() ? Selection.EMPTY : new Selection(mode, components, selectors);
    }
}
