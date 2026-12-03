package dev.autoui.logistics.model;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

public record Endpoint(BlockPos pos, Direction side) {}
