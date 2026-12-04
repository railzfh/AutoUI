package dev.autoui.client.registrar;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RegistrarSyncTest {
    private final RegistrarSync sync = new RegistrarSync();
    private static final BlockPos TARGET = new BlockPos(1, 64, 0);
    private static final BlockPos PLAYER = new BlockPos(0, 64, 0);

    @Test
    void startsWithOneReadAndDoesNotPollWhileIdle() {
        assertTrue(sync.tick(false, null, PLAYER));
        sync.sent();
        for (int i = 0; i < 100; i++) assertFalse(sync.tick(false, null, PLAYER));
    }

    @Test
    void keepsAnExplicitRefreshPendingUntilTheReadCooldownEnds() {
        sync.sent();
        sync.request();
        for (int i = 0; i < 39; i++) assertFalse(sync.tick(false, null, PLAYER));
        assertTrue(sync.tick(false, null, PLAYER));
    }

    @Test
    void aNewAimIsDebouncedAndProbedOnceEvenWithoutTheRegistrar() {
        sync.sent();
        for (int i = 0; i < 45; i++) assertFalse(sync.tick(false, TARGET.offset(i, 0, 0), PLAYER));
        for (int i = 0; i < 5; i++) assertFalse(sync.tick(false, TARGET, PLAYER));
        assertTrue(sync.tick(false, TARGET, PLAYER));
        sync.sent();
        for (int i = 0; i < 70; i++) assertFalse(sync.tick(false, TARGET, PLAYER));
        for (int i = 0; i < 5; i++) assertFalse(sync.tick(false, TARGET, PLAYER.east()));
        assertTrue(sync.tick(false, TARGET, PLAYER.east()));
    }

    @Test
    void displayDemandRefreshesAVisibleProjectionAtABoundedRate() {
        assertTrue(sync.tick(true, TARGET, PLAYER));
        sync.sent();
        for (int i = 0; i < 39; i++) assertFalse(sync.tick(true, TARGET, PLAYER));
        assertTrue(sync.tick(true, TARGET, PLAYER));
    }
}
