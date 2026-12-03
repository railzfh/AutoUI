package dev.autoui.logistics.media;

import dev.autoui.logistics.media.MediaLinkSpec.Endpoint;

/** Applies validated blueprint ports without emulating a player's ray-cast or invoking a start action. */
public final class BlueprintMediaBindings {
    private BlueprintMediaBindings() {}

    public static void replace(MediaLineSection media, Endpoint energySource, Endpoint energyTarget,
                               Endpoint fluidSource, Endpoint fluidTarget) {
        replace(media, MediaKind.ENERGY, energySource, energyTarget);
        replace(media, MediaKind.FLUID, fluidSource, fluidTarget);
    }

    private static void replace(MediaLineSection media, MediaKind kind, Endpoint source, Endpoint target) {
        var link = media.link(kind);
        link.configure(source, target, link.spec.budget(), link.spec.fluidFilter());
    }
}
