package dev.autoui.logistics.chemical;

/** Exact sided tank access. No operation may silently fall back to a different tank or face. */
public interface ChemicalPort {
    int tanks();
    ChemicalStack contents(int tank);
    long capacity(int tank);
    /** Checks the material, not whether the tank currently has room. */
    default boolean accepts(int tank, ChemicalStack sample) { return true; }
    ChemicalStack extract(int tank, long amount, boolean simulate);
    /** Returns the unaccepted remainder, never the inserted amount. */
    ChemicalStack insert(int tank, ChemicalStack offer, boolean simulate);

    /** Reference shared by identical handler views, valid only for this world probe. */
    default Object backingIdentity() { return this; }

    /** Physical tank reference on this face, or null if unknown. Do not retain it beyond this probe. */
    default Object tankIdentity(int tank) { return backingIdentity(); }
}
