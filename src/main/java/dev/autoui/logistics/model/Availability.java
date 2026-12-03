package dev.autoui.logistics.model;

public enum Availability {
    UNKNOWN, UNBOUND, AVAILABLE, UNLOADED, MISSING, INACCESSIBLE;

    public boolean fault() { return this == UNLOADED || this == MISSING || this == INACCESSIBLE; }
}
