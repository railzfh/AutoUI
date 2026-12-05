package dev.autoui.logistics.model;

public enum Availability {
    UNKNOWN, UNBOUND, AVAILABLE, UNLOADED, MISSING, INACCESSIBLE, OUT_OF_RANGE;

    public boolean fault() { return this == UNLOADED || this == MISSING || this == INACCESSIBLE; }
}
