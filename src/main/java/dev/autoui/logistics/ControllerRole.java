package dev.autoui.logistics;

public enum ControllerRole {
    DENIED, VIEWER, COLLABORATOR, OWNER;

    public boolean canRead() { return this != DENIED; }
    public boolean canWrite() { return this == COLLABORATOR || this == OWNER; }
    public boolean canManage() { return this == OWNER; }

    boolean assignable() { return this == VIEWER || this == COLLABORATOR; }
}
