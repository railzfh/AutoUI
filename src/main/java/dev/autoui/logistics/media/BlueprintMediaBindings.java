package dev.autoui.logistics.media;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Placement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaPort;
import dev.autoui.canvas.blueprint.WorkflowBlueprint.MediaSpec;
import dev.autoui.logistics.media.MediaLinkSpec.Endpoint;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Resolves a complete media replacement before the caller commits any line changes. */
public final class BlueprintMediaBindings {
    private BlueprintMediaBindings() {}

    public static final class Prepared {
        private final MediaLinkSpec energy, fluid;

        private Prepared(MediaLinkSpec energy, MediaLinkSpec fluid) {
            this.energy = energy;
            this.fluid = fluid;
        }

        public void applyTo(MediaLineSection media) {
            configure(media, energy);
            configure(media, fluid);
        }
    }

    public static Prepared prepare(List<MediaSpec> media, Map<Integer, Placement> placements) {
        var links = new EnumMap<MediaKind, MediaLinkSpec>(MediaKind.class);
        for (var kind : MediaKind.values()) {
            links.put(kind, new MediaLinkSpec(kind.slotId(), kind, null, null, false, kind.defaultBudget(), null));
        }
        for (var link : media) {
            var kind = link.kind();
            var source = endpoint(link.source(), Port.media(kind, true), placements);
            var target = endpoint(link.target(), Port.media(kind, false), placements);
            var spec = new MediaLinkSpec(kind.slotId(), kind, source, target, false, link.budget(), link.filter());
            if (source != null && target != null && spec.validate() != MediaLinkSpec.Validation.VALID) {
                throw new IllegalArgumentException("Invalid blueprint media binding");
            }
            links.put(kind, spec);
        }
        return new Prepared(links.get(MediaKind.ENERGY), links.get(MediaKind.FLUID));
    }

    /** Snapshot configuration without the independently changing run state or telemetry. */
    public static List<MediaLinkSpec> configuration(MediaLineSection media) {
        return List.of(configuration(media.link(MediaKind.ENERGY).spec), configuration(media.link(MediaKind.FLUID).spec));
    }

    private static MediaLinkSpec configuration(MediaLinkSpec spec) {
        return spec.enabled() ? new MediaLinkSpec(spec.id(), spec.kind(), spec.source(), spec.target(), false,
                spec.budget(), spec.fluidFilter()) : spec;
    }

    private static Endpoint endpoint(MediaPort port, Port capability, Map<Integer, Placement> placements) {
        if (port == null) return null;
        var placement = placements.get(port.device());
        var side = placement == null ? null : placement.faces().get(capability);
        if (side == null) throw new IllegalArgumentException("Missing blueprint media port");
        var pos = placement.pos();
        return new Endpoint(pos.getX(), pos.getY(), pos.getZ(), MediaLinkSpec.Side.valueOf(side.name()));
    }

    private static void configure(MediaLineSection media, MediaLinkSpec spec) {
        media.link(spec.kind()).configure(spec.source(), spec.target(), spec.budget(), spec.fluidFilter());
    }
}
