package dev.autoui.client;

import dev.autoui.logistics.ControllerRole;
import dev.autoui.logistics.HostToken;

import java.util.Objects;

final class ControllerScreenSession {
    private final HostToken token;
    private boolean closed;

    ControllerScreenSession(HostToken token) { this.token = Objects.requireNonNull(token); }

    HostToken token() { return token; }
    boolean active(HostToken issued) { return !closed && token.equals(issued); }
    void close() { closed = true; }

    ControllerRole role(boolean displayed, HostToken issued, HostToken described, ControllerRole reported) {
        return displayed && active(issued) && token.equals(described) ? reported : ControllerRole.DENIED;
    }
}
