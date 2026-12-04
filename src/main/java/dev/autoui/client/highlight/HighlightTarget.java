package dev.autoui.client.highlight;

import java.util.Objects;

/** A pinned block location; the manager sets its expiration using the manager's clock. */
public record HighlightTarget(String dimensionId, int x, int y, int z, Kind kind, String label, long expiresAtMs, int rgb) {
    public HighlightTarget(String dimensionId, int x, int y, int z, Kind kind, String label, long expiresAtMs) {
        this(dimensionId, x, y, z, kind, label, expiresAtMs, kind.rgb());
    }

    public HighlightTarget {
        Objects.requireNonNull(dimensionId, "dimensionId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(label, "label");
    }

    public enum Kind {
        FAULT(0xFF4040),
        SOURCE(0xFF962B),
        MACHINE(0x39DBE5),
        TARGET(0x438FFF),
        RELAY(0xB464FF),
        CONTROLLER(0x75E49B);

        private final int rgb;

        Kind(int rgb) {
            this.rgb = rgb;
        }

        public int rgb() {
            return rgb;
        }
    }
}
