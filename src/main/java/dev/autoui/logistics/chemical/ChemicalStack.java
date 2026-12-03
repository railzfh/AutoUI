package dev.autoui.logistics.chemical;

import net.minecraft.resources.ResourceLocation;

import java.util.Objects;
import java.util.function.Predicate;

/** Detached quantity and registry identity; tag membership follows the live registry. */
public record ChemicalStack(ResourceLocation id, long amount, Predicate<ResourceLocation> tags) {
    private static final Predicate<ResourceLocation> NO_TAGS = tag -> false;
    public static final ChemicalStack EMPTY = new ChemicalStack(null, 0, NO_TAGS);

    public ChemicalStack(ResourceLocation id, long amount) {
        this(id, amount, NO_TAGS);
    }

    public ChemicalStack {
        if (amount < 0 || (amount == 0) != (id == null)) throw new IllegalArgumentException("Invalid chemical stack");
        Objects.requireNonNull(tags);
    }

    public boolean isEmpty() { return amount == 0; }
    public boolean is(ResourceLocation tag) { return !isEmpty() && tags.test(tag); }
    public ChemicalStack withAmount(long amount) {
        return amount == this.amount ? this : amount == 0 ? EMPTY : new ChemicalStack(id, amount, tags);
    }
}
