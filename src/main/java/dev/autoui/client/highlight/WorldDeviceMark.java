package dev.autoui.client.highlight;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.Objects;

/** One registered device in the current authorized snapshot, with independent inspection membership. */
public record WorldDeviceMark(String id, String dimension, BlockPos pos, Direction front,
                              int rgb, boolean lost, boolean inspection) {
    public WorldDeviceMark {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(dimension, "dimension");
        Objects.requireNonNull(front, "front");
        pos = Objects.requireNonNull(pos, "pos").immutable();
    }
}
