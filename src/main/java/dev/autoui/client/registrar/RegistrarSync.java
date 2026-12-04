package dev.autoui.client.registrar;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.Objects;

/** Throttles full v24 reads without polling indefinitely when the HUD has nothing to show. */
final class RegistrarSync {
    private static final int INTERVAL = 40, AIM_DWELL = 6;
    private int cooldown, dwell;
    private BlockPos aim, viewer;
    private Component lockKey;
    private boolean pending = true, probe;

    void request() { pending = true; }

    boolean tick(boolean ongoing, BlockPos target, BlockPos player, Component heldKey) {
        if (!Objects.equals(aim, target) || target != null
                && (!Objects.equals(viewer, player) || !Objects.equals(lockKey, heldKey))) {
            aim = target;
            viewer = player;
            lockKey = heldKey;
            dwell = 0;
            probe = target != null;
        }
        if (probe && dwell < AIM_DWELL) dwell++;
        if (cooldown > 0) cooldown--;
        return cooldown == 0 && (pending || ongoing || probe && dwell >= AIM_DWELL);
    }

    void sent() {
        cooldown = INTERVAL;
        pending = false;
        probe = false;
    }
}
