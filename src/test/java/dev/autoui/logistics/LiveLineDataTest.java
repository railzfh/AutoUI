package dev.autoui.logistics;

import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveLineDataTest {
    private static final UUID OWNER = new UUID(0, 1);

    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void newAndReloadedLinesHaveAnEmptyGraphAndArePaused() {
        var original = new LiveLineData();
        assertNotNull(original.editLines(OWNER).active().dag, "new lines must have a graph");
        var tag = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        assertEquals(2, tag.getInt("version"));
        var reloaded = LiveLineData.load(tag, RegistryAccess.EMPTY);
        var line = reloaded.find(OWNER);
        assertEquals("line-1", line.id);
        assertTrue(line.dag.graph.nodes().isEmpty());
        assertTrue(line.dag.graph.edges().isEmpty());
        assertFalse(line.running || line.desiredRunning);
    }

    @Test
    void unsupportedTablesResetInsteadOfImportingSavedOwnersOrResumeIntent() {
        for (int version : new int[] {0, 1, 3}) {
            var root = new CompoundTag();
            if (version != 0) root.putInt("version", version);
            var player = new CompoundTag();
            player.putUUID("owner", OWNER);
            player.putLong("controller_pos", 1L);
            var line = new CompoundTag();
            line.putString("id", "line-6");
            line.putBoolean("auto_resume", true);
            line.putBoolean("desired_running", true);
            var lines = new ListTag();
            lines.add(line);
            player.put("lines", lines);
            var players = new ListTag();
            players.add(player);
            root.put("players", players);

            var reset = LiveLineData.load(root, RegistryAccess.EMPTY);
            assertNull(reset.findLines(OWNER));
            assertTrue(reset.isDirty(), "reset table must be rewritten on the next save");
            assertTrue(reset.save(new CompoundTag(), RegistryAccess.EMPTY).getList("players", Tag.TAG_COMPOUND).isEmpty());
        }
    }

    @Test
    void malformedTransitIsPreservedButNeverBecomesDroppableItems() {
        var original = new LiveLineData();
        original.editLines(OWNER);
        var tag = original.save(new CompoundTag(), RegistryAccess.EMPTY);
        savedLine(tag).putString("item_dag_transit", "invalid recovery data");
        var data = LiveLineData.load(tag, RegistryAccess.EMPTY);
        var line = data.find(OWNER);
        assertTrue(line.dag.graph.nodes().isEmpty());
        assertFalse(line.dag.valid(), "malformed recovery data quarantines the graph");
        assertEquals(0, line.pendingCount());
        assertTrue(line.hasPendingItems(), "unparseable data still blocks destructive edits");
        assertEquals("invalid recovery data", savedLine(data.save(new CompoundTag(), RegistryAccess.EMPTY)).getString("item_dag_transit"));
    }

    @Test
    void oversizedHeldStocksCannotWrapTheCountAndAllowDeletion() {
        var line = new LiveLineData.Line(1, "");
        line.dag.edge(0).pending = new ItemStack(Items.IRON_INGOT, Integer.MAX_VALUE);
        line.dag.edge(1).pending = new ItemStack(Items.GOLD_INGOT, 1);
        assertEquals(Integer.MAX_VALUE, line.pendingCount());
        assertTrue(line.hasPendingItems());
    }

    private static CompoundTag savedLine(CompoundTag root) {
        return root.getList("players", Tag.TAG_COMPOUND).getCompound(0).getList("lines", Tag.TAG_COMPOUND).getCompound(0);
    }
}
