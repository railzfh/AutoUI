package dev.autoui.logistics.dag;

import dev.autoui.logistics.chemical.ChemicalStack;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.neoforge.fluids.FluidStack;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** A compiled rule for one medium. Exact rules apply the sampled patch to every selector. */
public final class EdgeFilter {
    public enum Mode { ALLOWLIST, DENYLIST }
    public enum ComponentMode { IGNORE_COMPONENTS, EXACT_COMPONENTS }

    public static final int MAX_SELECTOR_LENGTH = DagGraph.MAX_ITEM_ID_LENGTH + 2;
    public static final int MAX_PATCH_BYTES = 768;
    public static final int MAX_ENCODED_PATCH_LENGTH = 4 * ((MAX_PATCH_BYTES + 2) / 3);
    private static final int MAX_PATCH_HEAP = 8 * 1024, MAX_PATCH_DEPTH = 16, MAX_PATCH_COMPONENTS = 32;
    private static final byte[] NO_PATCH = new byte[0];

    public record Selection(Mode mode, ComponentMode components, List<String> selectors) {
        public static final Selection EMPTY = new Selection(Mode.ALLOWLIST, ComponentMode.IGNORE_COMPONENTS, List.of());

        public Selection {
            if (mode == null || components == null || selectors == null) throw new IllegalArgumentException("Missing edge filter");
            if (selectors.size() > DagGraph.MAX_ALLOW) throw new IllegalArgumentException("Selector count exceeds limit");
            var unique = new HashSet<String>();
            boolean positive = false, veto = false;
            for (var selector : selectors) {
                if (selector == null || selector.length() > MAX_SELECTOR_LENGTH) {
                    throw new IllegalArgumentException("Invalid filter selector");
                }
                int namespaceStart = namespaceStart(selector);
                if (namespaceStart == 0) {
                    selectorId(selector);
                } else {
                    var namespace = selector.substring(namespaceStart);
                    if (namespace.isEmpty() || namespace.length() > DagGraph.MAX_ITEM_ID_LENGTH
                            || !ResourceLocation.isValidNamespace(namespace)) {
                        throw new IllegalArgumentException("Invalid filter namespace");
                    }
                }
                positive |= namespaceStart != 2;
                veto |= namespaceStart == 2;
                if (!unique.add(selector)) throw new IllegalArgumentException("Duplicate filter selector");
            }
            if (veto && (mode != Mode.ALLOWLIST || !positive)) {
                throw new IllegalArgumentException("Namespace vetoes require an allowlist with a positive selector");
            }
            selectors = List.copyOf(selectors);
            if (selectors.isEmpty() && (mode != Mode.ALLOWLIST || components != ComponentMode.IGNORE_COMPONENTS)) {
                throw new IllegalArgumentException("Empty filters must be fallback rules");
            }
        }

        public boolean isEmpty() { return selectors.isEmpty(); }
        public boolean isExact() { return components == ComponentMode.EXACT_COMPONENTS; }
    }

    public static final EdgeFilter NONE = new EdgeFilter(null, Selection.EMPTY, NO_PATCH, null, null, null, null);

    private final MediaType media;
    private final Selection selection;
    private final byte[] encoded;
    private final Members<Item> items;
    private final Members<Fluid> fluids;
    private final ChemicalMembers chemicals;
    private final ExactPatch exact;

    private EdgeFilter(MediaType media, Selection selection, byte[] encoded, Members<Item> items, Members<Fluid> fluids,
                       ChemicalMembers chemicals, ExactPatch exact) {
        this.media = media;
        this.selection = selection;
        this.encoded = encoded;
        this.items = items;
        this.fluids = fluids;
        this.chemicals = chemicals;
        this.exact = exact;
    }

    public Selection selection() { return selection; }
    public boolean isEmpty() { return selection.isEmpty(); }
    public boolean supports(MediaType type) { return isEmpty() || media == type; }
    int patchBytes() { return encoded.length; }

    /** Detached patch already validated when this rule was compiled. */
    public DataComponentPatch componentPatch() { return exact == null ? DataComponentPatch.EMPTY : exact.patch; }

    public static EdgeFilter create(MediaType media, Selection selection, DataComponentPatch sample,
                                    HolderLookup.Provider registries) {
        if (!selection.isExact()) {
            if (!sample.isEmpty()) throw new IllegalArgumentException("An ignore-components rule cannot store a patch");
            return decode(media, selection, NO_PATCH, registries);
        }
        requireComponents(media);
        byte[] bytes = encodePatch(sample, registries);
        var detached = decodePatch(bytes, registries);
        if (!sample.equals(detached)) throw new IllegalArgumentException("Component patch cannot round-trip");
        return compile(media, selection, bytes, new ExactPatch(detached));
    }

    /** Changes selectors or mode without requiring the owner to hold the exact sample again. */
    public EdgeFilter reselect(MediaType type, Selection next) {
        if (next.isExact() && (exact == null || media != type)) throw new IllegalArgumentException("Missing exact sample");
        return compile(type, next, next.isExact() ? encoded : NO_PATCH, next.isExact() ? exact : null);
    }

    public String encodedComponents() { return Base64.getEncoder().encodeToString(encoded); }

    public static EdgeFilter decode(MediaType media, Selection selection, String encoded, HolderLookup.Provider registries) {
        if (encoded == null || encoded.length() > MAX_ENCODED_PATCH_LENGTH) {
            throw new IllegalArgumentException("Encoded patch exceeds size limit");
        }
        return decode(media, selection, Base64.getDecoder().decode(encoded), registries);
    }

    static EdgeFilter decode(MediaType media, Selection selection, byte[] encoded, HolderLookup.Provider registries) {
        if (selection.isExact() != (encoded.length != 0)) throw new IllegalArgumentException("Invalid filter patch presence");
        if (!selection.isEmpty()) requireMedia(media);
        if (selection.isExact()) requireComponents(media);
        return compile(media, selection, encoded, selection.isExact() ? new ExactPatch(decodePatch(encoded, registries)) : null);
    }

    void writeComponents(DataOutput output) throws IOException {
        output.writeShort(encoded.length);
        output.write(encoded);
    }

    private static EdgeFilter compile(MediaType media, Selection selection, byte[] encoded, ExactPatch exact) {
        if (selection.isEmpty()) return NONE;
        requireMedia(media);
        return switch (media) {
            case ITEM -> new EdgeFilter(media, selection, encoded, Members.compile(BuiltInRegistries.ITEM, selection), null, null, exact);
            case FLUID -> new EdgeFilter(media, selection, encoded, null, Members.compile(BuiltInRegistries.FLUID, selection), null, exact);
            case CHEMICAL -> new EdgeFilter(media, selection, NO_PATCH, null, null, ChemicalMembers.compile(selection), null);
            case ENERGY -> throw new IllegalArgumentException("FE cannot filter material");
        };
    }

    private static void requireMedia(MediaType media) {
        if (media == null || media == MediaType.ENERGY) throw new IllegalArgumentException("FE cannot filter material");
    }

    private static void requireComponents(MediaType media) {
        if (media != MediaType.ITEM && media != MediaType.FLUID) {
            throw new IllegalArgumentException("Only items and fluids support component filters");
        }
    }

    public boolean matches(ItemStack stack) {
        if (items == null || stack.isEmpty()) return false;
        return accept(selects(stack.getItem()) && (exact == null
                || (expectsEmptyPatch() ? stack.isComponentsPatchEmpty() : matchesPatch(stack.getComponentsPatch()))));
    }

    public boolean matches(FluidStack stack) {
        if (fluids == null || stack.isEmpty()) return false;
        return accept(selects(stack.getFluid()) && (exact == null
                || (expectsEmptyPatch() ? stack.isComponentsPatchEmpty() : matchesPatch(stack.getComponentsPatch()))));
    }

    public boolean matches(ChemicalStack stack) {
        return chemicals != null && !stack.isEmpty() && accept(chemicals.contains(stack));
    }

    boolean selects(Item item) { return items.contains(item, item.builtInRegistryHolder()); }
    boolean selects(Fluid fluid) { return fluids.contains(fluid, fluid.builtInRegistryHolder()); }
    boolean expectsEmptyPatch() { return exact.types.length == 0; }
    boolean matchesPatch(DataComponentPatch patch) { return exact.matches(patch); }
    boolean accept(boolean matches) { return matches == (selection.mode() == Mode.ALLOWLIST); }

    private static int namespaceStart(String selector) {
        return selector.startsWith("@") ? 1 : selector.startsWith("!@") ? 2 : 0;
    }

    private static ResourceLocation selectorId(String selector) {
        String raw = selector.startsWith("#") ? selector.substring(1) : selector;
        var id = ResourceLocation.tryParse(raw);
        if (raw.length() > DagGraph.MAX_ITEM_ID_LENGTH || id == null || id.getNamespace().isEmpty()
                || id.getPath().isEmpty() || !raw.equals(id.toString())) {
            throw new IllegalArgumentException("Expected a namespaced filter selector");
        }
        return id;
    }

    private record Namespaces(Set<String> includes, Set<String> vetoes) {
        static Namespaces compile(Selection selection) {
            var includes = new HashSet<String>();
            var vetoes = new HashSet<String>();
            for (var selector : selection.selectors()) {
                int start = namespaceStart(selector);
                if (start == 1) includes.add(selector.substring(start));
                if (start == 2) vetoes.add(selector.substring(start));
            }
            return includes.isEmpty() && vetoes.isEmpty() ? null
                    : new Namespaces(Set.copyOf(includes), Set.copyOf(vetoes));
        }
    }

    private record Members<T>(Set<T> ids, List<TagKey<T>> tags, Namespaces namespaces) {
        static <T> Members<T> compile(Registry<T> registry, Selection selection) {
            var ids = new HashSet<T>();
            var tags = new ArrayList<TagKey<T>>();
            for (var selector : selection.selectors()) {
                if (namespaceStart(selector) != 0) continue;
                var id = selectorId(selector);
                if (selector.startsWith("#")) {
                    var tag = TagKey.create(registry.key(), id);
                    if (registry.getTag(tag).isEmpty()) throw new IllegalArgumentException("Unknown filter tag");
                    tags.add(tag);
                } else {
                    ids.add(registry.getOptional(id).orElseThrow(() -> new IllegalArgumentException("Unknown filter ID")));
                }
            }
            return new Members<>(Set.copyOf(ids), List.copyOf(tags), Namespaces.compile(selection));
        }

        boolean contains(T value, Holder.Reference<T> holder) {
            if (namespaces != null && holder.isBound()) {
                var namespace = holder.key().location().getNamespace();
                if (namespaces.vetoes().contains(namespace)) return false;
                if (namespaces.includes().contains(namespace)) return true;
            }
            if (ids.contains(value)) return true;
            for (int i = 0; i < tags.size(); i++) if (holder.is(tags.get(i))) return true;
            return false;
        }
    }

    private record ChemicalMembers(Set<ResourceLocation> ids, List<ResourceLocation> tags, Namespaces namespaces) {
        static ChemicalMembers compile(Selection selection) {
            // The graph can load without Mekanism; tags are tested against the live sample's registry holder.
            var ids = new HashSet<ResourceLocation>();
            var tags = new ArrayList<ResourceLocation>();
            for (var selector : selection.selectors()) {
                if (namespaceStart(selector) != 0) continue;
                var id = selectorId(selector);
                if (selector.startsWith("#")) tags.add(id);
                else ids.add(id);
            }
            return new ChemicalMembers(Set.copyOf(ids), List.copyOf(tags), Namespaces.compile(selection));
        }

        boolean contains(ChemicalStack stack) {
            if (namespaces != null) {
                var namespace = stack.id().getNamespace();
                if (namespaces.vetoes().contains(namespace)) return false;
                if (namespaces.includes().contains(namespace)) return true;
            }
            if (ids.contains(stack.id())) return true;
            for (int i = 0; i < tags.size(); i++) if (stack.is(tags.get(i))) return true;
            return false;
        }
    }

    private static final class ExactPatch {
        private final DataComponentPatch patch;
        private final DataComponentType<?>[] types;
        private final Optional<?>[] values;

        ExactPatch(DataComponentPatch patch) {
            this.patch = patch;
            types = new DataComponentType<?>[patch.size()];
            values = new Optional<?>[types.length];
            int i = 0;
            for (var entry : patch.entrySet()) {
                types[i] = entry.getKey();
                values[i++] = entry.getValue();
            }
        }

        boolean matches(DataComponentPatch live) {
            if (live.size() != types.length) return false;
            for (int i = 0; i < types.length; i++) if (!values[i].equals(live.get(types[i]))) return false;
            return true;
        }
    }

    private static byte[] encodePatch(DataComponentPatch patch, HolderLookup.Provider registries) {
        if (patch.size() > MAX_PATCH_COMPONENTS) throw new IllegalArgumentException("Component count exceeds limit");
        if (patch.entrySet().stream().anyMatch(entry -> entry.getKey().isTransient())) {
            throw new IllegalArgumentException("Transient components cannot be saved in a filter");
        }
        var tag = DataComponentPatch.CODEC.encodeStart(registries.createSerializationContext(NbtOps.INSTANCE), patch)
                .getOrThrow(IllegalArgumentException::new);
        if (!(tag instanceof CompoundTag compound)) throw new IllegalArgumentException("Expected a component compound");
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(new OutputStream() {
            @Override public void write(int value) { requireSpace(1); bytes.write(value); }
            @Override public void write(byte[] value, int offset, int length) {
                requireSpace(length);
                bytes.write(value, offset, length);
            }
            private void requireSpace(int length) {
                if (length > MAX_PATCH_BYTES - bytes.size()) throw new IllegalArgumentException("Component patch exceeds size limit");
            }
        })) {
            NbtIo.write(compound, output);
        } catch (IOException malformed) {
            throw new IllegalArgumentException("Invalid component patch", malformed);
        }
        return bytes.toByteArray();
    }

    private static DataComponentPatch decodePatch(byte[] bytes, HolderLookup.Provider registries) {
        if (bytes.length > MAX_PATCH_BYTES) throw new IllegalArgumentException("Component patch exceeds size limit");
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            var tag = NbtIo.read(input, new NbtAccounter(MAX_PATCH_HEAP, MAX_PATCH_DEPTH));
            if (tag.size() > MAX_PATCH_COMPONENTS || input.read() != -1) throw new IllegalArgumentException("Invalid component patch");
            var patch = DataComponentPatch.CODEC.parse(registries.createSerializationContext(NbtOps.INSTANCE), tag)
                    .getOrThrow(IllegalArgumentException::new);
            if (patch.size() != tag.size()) throw new IllegalArgumentException("Duplicate component in patch");
            return patch;
        } catch (IOException | RuntimeException malformed) {
            throw new IllegalArgumentException("Invalid component patch", malformed);
        }
    }

    @Override public boolean equals(Object other) {
        return other instanceof EdgeFilter filter && media == filter.media && selection.equals(filter.selection)
                && Objects.equals(rawPatch(), filter.rawPatch());
    }

    @Override public int hashCode() { return Objects.hash(media, selection, rawPatch()); }

    private DataComponentPatch rawPatch() { return exact == null ? null : exact.patch; }
}
