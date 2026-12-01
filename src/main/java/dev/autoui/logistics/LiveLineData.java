package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import dev.autoui.logistics.LiveLineNetwork.Status;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

final class LiveLineData extends SavedData {
    private static final Factory<LiveLineData> FACTORY = new Factory<>(LiveLineData::new, LiveLineData::load);
    private final Map<UUID, Line> lines = new HashMap<>();

    static LiveLineData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(FACTORY, "autoui_item_lines");
    }

    Line find(UUID player) { return lines.get(player); }
    Line edit(UUID player) { return lines.computeIfAbsent(player, id -> new Line()); }

    static final class Line {
        Endpoint source;
        Endpoint target;
        ItemStack pending = ItemStack.EMPTY;
        boolean running;
        int moved;
        Status status = Status.WAITING;

        void stop() {
            running = false;
            status = Status.WAITING;
            moved = 0;
        }

        Snapshot snapshot() {
            var visible = source == null || target == null ? Status.UNBOUND : running ? status : Status.PAUSED;
            return new Snapshot(source, target, running, visible, moved, pending.getCount());
        }
    }

    static LiveLineData load(CompoundTag tag, HolderLookup.Provider registries) {
        var data = new LiveLineData();
        for (Tag element : tag.getList("lines", Tag.TAG_COMPOUND)) {
            var lineTag = (CompoundTag) element;
            if (!lineTag.hasUUID("owner")) continue;
            var line = data.edit(lineTag.getUUID("owner"));
            line.source = readEndpoint(lineTag.getCompound("source"));
            line.target = readEndpoint(lineTag.getCompound("target"));
            line.pending = ItemStack.parseOptional(registries, lineTag.getCompound("pending"));
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        var list = new ListTag();
        lines.forEach((owner, line) -> {
            var lineTag = new CompoundTag();
            lineTag.putUUID("owner", owner);
            if (line.source != null) lineTag.put("source", writeEndpoint(line.source));
            if (line.target != null) lineTag.put("target", writeEndpoint(line.target));
            if (!line.pending.isEmpty()) lineTag.put("pending", line.pending.saveOptional(registries));
            list.add(lineTag);
        });
        tag.put("lines", list);
        return tag;
    }

    private static Endpoint readEndpoint(CompoundTag tag) {
        var direction = Direction.byName(tag.getString("side"));
        return direction == null ? null : new Endpoint(BlockPos.of(tag.getLong("pos")), direction);
    }

    private static CompoundTag writeEndpoint(Endpoint endpoint) {
        var tag = new CompoundTag();
        tag.putLong("pos", endpoint.pos().asLong());
        tag.putString("side", endpoint.side().getName());
        return tag;
    }
}
