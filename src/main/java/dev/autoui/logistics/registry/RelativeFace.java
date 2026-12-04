package dev.autoui.logistics.registry;

import net.minecraft.core.Direction;

/** Wire and save codes for a device face, independent of Minecraft Direction ordering. */
public enum RelativeFace {
    FRONT(0), BACK(1), LEFT(2), RIGHT(3), UP(4), DOWN(5);

    private final int code;

    RelativeFace(int code) { this.code = code; }

    public int code() { return code; }

    public static RelativeFace fromCode(int code) {
        return switch (code) {
            case 0 -> FRONT;
            case 1 -> BACK;
            case 2 -> LEFT;
            case 3 -> RIGHT;
            case 4 -> UP;
            case 5 -> DOWN;
            default -> throw new IllegalArgumentException("Invalid relative face: " + code);
        };
    }

    public Direction resolve(Direction front) {
        requireHorizontal(front);
        return switch (this) {
            case FRONT -> front;
            case BACK -> front.getOpposite();
            case LEFT -> front.getClockWise();
            case RIGHT -> front.getCounterClockWise();
            case UP -> Direction.UP;
            case DOWN -> Direction.DOWN;
        };
    }

    public static RelativeFace fromPhysical(Direction front, Direction side) {
        requireHorizontal(front);
        if (side == front) return FRONT;
        if (side == front.getOpposite()) return BACK;
        if (side == Direction.UP) return UP;
        if (side == Direction.DOWN) return DOWN;
        if (side == front.getClockWise()) return LEFT;
        if (side == front.getCounterClockWise()) return RIGHT;
        throw new IllegalArgumentException("Invalid physical side");
    }

    private static void requireHorizontal(Direction front) {
        if (front == null || !front.getAxis().isHorizontal()) throw new IllegalArgumentException("Front must be horizontal");
    }
}
