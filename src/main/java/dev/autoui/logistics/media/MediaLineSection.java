package dev.autoui.logistics.media;

import dev.autoui.logistics.media.MediaLinkSpec.Endpoint;
import dev.autoui.logistics.media.MediaLinkSpec.FluidFilter;
import dev.autoui.logistics.media.MediaLinkSpec.Side;
import dev.autoui.logistics.media.MediaSnapshot.Port;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

/** Per-line configuration and ephemeral observations. Never stores live capability handles. */
public final class MediaLineSection {
    private final Link energy = new Link(MediaKind.ENERGY);
    private final Link fluid = new Link(MediaKind.FLUID);

    Link link(MediaKind kind) { return switch (kind) { case ENERGY -> energy; case FLUID -> fluid; }; }
    public boolean hasRunning() { return energy.spec.enabled() || fluid.spec.enabled(); }
    public boolean hasFault() { return energy.fault() || fluid.fault(); }
    public void pauseAll() { energy.pause(); fluid.pause(); }

    public MediaSnapshot snapshot(long tick) { return new MediaSnapshot(energy.snapshot(tick), fluid.snapshot(tick)); }

    public void read(CompoundTag tag) {
        readLink(energy, tag.getCompound("energy"));
        readLink(fluid, tag.getCompound("fluid"));
    }

    public CompoundTag write() {
        var tag = new CompoundTag();
        var energyTag = writeLink(energy.spec);
        var fluidTag = writeLink(fluid.spec);
        if (!energyTag.isEmpty()) tag.put("energy", energyTag);
        if (!fluidTag.isEmpty()) tag.put("fluid", fluidTag);
        return tag;
    }

    private static void readLink(Link link, CompoundTag tag) {
        var kind = link.spec.kind();
        var source = readEndpoint(tag.getCompound("source"));
        var target = readEndpoint(tag.getCompound("target"));
        int budget = tag.contains("budget", Tag.TAG_INT) ? tag.getInt("budget") : kind.defaultBudget();
        FluidFilter filter = null;
        if (kind == MediaKind.FLUID && tag.contains("filter", Tag.TAG_STRING)) {
            try {
                filter = new FluidFilter(tag.getString("filter"));
            } catch (IllegalArgumentException ignored) {
                // Do not restore bindings with an invalid allow rule as an unrestricted link.
                source = target = null;
            }
        }
        if (source != null && target != null && new MediaLinkSpec(kind.slotId(), kind, source, target, false, budget, filter)
                .validate() != MediaLinkSpec.Validation.VALID) source = target = null;
        link.configure(source, target, budget, filter);
    }

    private static CompoundTag writeLink(MediaLinkSpec spec) {
        var tag = new CompoundTag();
        if (spec.source() != null) tag.put("source", writeEndpoint(spec.source()));
        if (spec.target() != null) tag.put("target", writeEndpoint(spec.target()));
        if (spec.fluidFilter() != null) tag.putString("filter", spec.fluidFilter().rule());
        if (!tag.isEmpty() || spec.budget() != spec.kind().defaultBudget()) tag.putInt("budget", spec.budget());
        return tag;
    }

    private static Endpoint readEndpoint(CompoundTag tag) {
        if (!tag.contains("pos", Tag.TAG_LONG)) return null;
        var name = tag.getString("side");
        for (var side : Side.values()) {
            if (!side.name().equals(name)) continue;
            var pos = BlockPos.of(tag.getLong("pos"));
            return new Endpoint(pos.getX(), pos.getY(), pos.getZ(), side);
        }
        return null;
    }

    private static CompoundTag writeEndpoint(Endpoint endpoint) {
        var tag = new CompoundTag();
        tag.putLong("pos", BlockPos.asLong(endpoint.x(), endpoint.y(), endpoint.z()));
        tag.putString("side", endpoint.side().name());
        return tag;
    }

    static final class Link {
        MediaLinkSpec spec;
        Port source, target;
        int nextSourceTank;
        private MediaTransferStatus status;
        private int moved, lost;
        private MediaThroughputTracker throughput;

        private Link(MediaKind kind) {
            spec = new MediaLinkSpec(kind.slotId(), kind, null, null, false, kind.defaultBudget(), null);
            source = target = Port.unknown(null);
        }

        void configure(Endpoint input, Endpoint output, int budget, FluidFilter filter) {
            spec = new MediaLinkSpec(spec.id(), spec.kind(), input, output, false, budget, filter);
            source = Port.unknown(input);
            target = Port.unknown(output);
            status = null;
            moved = lost = nextSourceTank = 0;
            throughput = null;
        }

        void start() {
            if (spec.enabled()) return;
            setEnabled(true);
            status = null;
            moved = lost = 0;
        }

        void pause() {
            if (spec.enabled()) setEnabled(false);
        }

        private void setEnabled(boolean enabled) {
            spec = new MediaLinkSpec(spec.id(), spec.kind(), spec.source(), spec.target(), enabled, spec.budget(), spec.fluidFilter());
        }

        void record(long tick, MediaTransferStatus status, int moved, int lost) {
            this.status = status;
            this.moved = moved;
            this.lost = lost;
            if (moved > 0) {
                if (throughput == null) throughput = new MediaThroughputTracker(spec.kind());
                throughput.record(tick, moved);
            }
            if (lost > 0) pause();
        }

        boolean fault() { return MediaSnapshot.fault(spec.enabled(), lost, status, source, target); }

        MediaSnapshot.Link snapshot(long tick) {
            return new MediaSnapshot.Link(spec.kind(), source, target, spec.budget(), spec.fluidFilter(), spec.enabled(),
                    status, moved, lost, throughput == null ? 0 : throughput.unitsPerSecond(tick));
        }
    }
}
