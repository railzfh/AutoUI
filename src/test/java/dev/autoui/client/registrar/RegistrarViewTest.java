package dev.autoui.client.registrar;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RegistrarViewTest {
    static final String LINE = "line-1", OTHER = "line-2", WORLD = "minecraft:overworld";

    @Test
    void worldFiltersUseOwnershipReferencesAndScopedTagsWithoutLeakingLostOrOtherDimensions() {
        assertEquals(List.of(1, 2, 3, 7), targets("ALL", "", LINE));
        assertEquals(List.of(1, 2), targets("CANVAS", "", "GLOBAL"));
        assertEquals(List.of(2, 3), targets("GLOBAL", "", LINE));
        assertEquals(List.of(2), targets("ARRAY", "5", LINE));
        assertEquals(List.of(7), targets("ARRAY", "5", OTHER));
        assertEquals(List.of(1, 2), targets("TAG", "Input", LINE));
        assertEquals(List.of(3), targets("TAG", "Input", "GLOBAL"));
        assertTrue(targets("ARRAY", "x", LINE).isEmpty());
        assertTrue(targets("", "", LINE).isEmpty());
    }

    @Test
    void currentLineMembershipAloneMakesGlobalLostVisibleForRebinding() {
        var view = RegistrarView.read(snapshot("ALL", "", LINE));
        assertEquals(List.of("4", "8"), view.rebindChoices(LINE).stream().map(RegistrarView.Device::id).toList());
        assertEquals(List.of("4", "6"), view.rebindChoices("GLOBAL").stream().map(RegistrarView.Device::id).toList());
        assertEquals(List.of("6"), view.rebindChoices(OTHER).stream().map(RegistrarView.Device::id).toList());
    }

    @Test
    void deleteResetAndHighlightOffAreReadFromTheMostRecentServerSnapshot() {
        var snapshot = snapshot("ALL", "", LINE);
        snapshot.putBoolean("delete", true);
        snapshot.putString("rebind", "8");
        snapshot.putInt("array", 5);
        assertTrue(RegistrarView.read(snapshot).delete());

        snapshot.putBoolean("delete", false);
        snapshot.putBoolean("highlight", false);
        var reopened = RegistrarView.read(snapshot);
        assertFalse(reopened.delete());
        assertEquals(Set.of("Input"), reopened.selectedTags());
        assertEquals("8", reopened.rebind());
        assertEquals(5, reopened.array());
        assertTrue(reopened.highlightTargets(WORLD, LINE).isEmpty());
    }

    @Test
    void canvasReferenceSelectionAndColorRespectOwnerScope() {
        var snapshot = RegistrarView.read(snapshot("CANVAS", "", LINE));
        assertEquals("2", snapshot.binding(LINE, 0, 1).id());
        assertNull(snapshot.binding(OTHER, 0, 1));
        assertEquals(0xFF5010, snapshot.highlightTargets(WORLD, LINE).getFirst().rgb());
        assertEquals(0xFFFFFF, snapshot.highlightTargets(WORLD, LINE).getLast().rgb());
        assertEquals("Input lanes", snapshot.scope(LINE).arrays().getFirst().name());
        assertEquals("Input lanes", snapshot.arrayNames(LINE).get(0));
        assertEquals("Other lanes", snapshot.arrayNames(OTHER).get(1));
    }

    private static List<Integer> targets(String filter, String value, String scope) {
        return RegistrarView.read(snapshot(filter, value, scope)).highlightTargets(WORLD, LINE).stream()
                .map(device -> device.x()).toList();
    }

    static CompoundTag snapshot(String filter, String value, String scope) {
        var result = new CompoundTag();
        result.putString("scope", scope);
        result.putString("line", LINE);
        result.putString("dimension", WORLD);
        result.putString("rebind", "");
        result.putInt("array", -1);
        result.putBoolean("delete", false);
        result.putBoolean("highlight", true);
        result.putString("filter", filter);
        result.putString("filterValue", value);
        result.put("selectedTags", tags("Input"));
        var scopes = new ListTag();
        scopes.add(scope(LINE, 0xFF5010, "Input lanes"));
        scopes.add(scope(OTHER, 0x9010FF, "Other lanes"));
        scopes.add(scope("GLOBAL", 0xFF0000, null));
        result.put("scopes", scopes);
        var devices = new ListTag();
        devices.add(device(1, LINE, WORLD, "ACTIVE", LINE, 0, 0, 2, LINE));
        devices.add(device(2, "GLOBAL", WORLD, "ACTIVE", LINE, 0, 1, 5, LINE));
        devices.add(device(3, "GLOBAL", WORLD, "ACTIVE", "", 0, 0, -1, "GLOBAL"));
        devices.add(device(4, "GLOBAL", WORLD, "LOST", LINE, 3, 0, 5, LINE));
        devices.add(device(5, "GLOBAL", "minecraft:the_nether", "ACTIVE", "", 0, 0, -1, "GLOBAL"));
        devices.add(device(6, "GLOBAL", WORLD, "LOST", OTHER, 0, 0, 5, OTHER));
        devices.add(device(7, OTHER, WORLD, "ACTIVE", OTHER, 1, 0, 5, OTHER));
        devices.add(device(8, LINE, WORLD, "LOST", LINE, 2, 0, 2, LINE));
        result.put("devices", devices);
        return result;
    }

    private static CompoundTag scope(String id, int color, String arrayName) {
        var result = new CompoundTag();
        result.putString("id", id);
        result.putString("name", id);
        result.putInt("color", color);
        result.put("tags", tags("Input"));
        var arrays = new ListTag();
        if (arrayName != null) {
            var array = new CompoundTag();
            array.putInt("id", 5);
            array.putString("name", arrayName);
            arrays.add(array);
        }
        result.put("arrays", arrays);
        return result;
    }

    private static CompoundTag device(int x, String owner, String dimension, String status, String line,
                                      int node, int member, int array, String tagScope) {
        var device = new CompoundTag();
        device.putString("id", Integer.toString(x));
        device.putString("scope", owner);
        device.putString("dimension", dimension);
        device.putLong("pos", new BlockPos(x, 64, 0).asLong());
        device.putString("front", "north");
        device.putString("block", "minecraft:chest");
        device.putString("status", status);
        var byScope = new CompoundTag();
        byScope.put(tagScope, tags("Input"));
        device.put("tags", byScope);
        var refs = new ListTag();
        if (!line.isEmpty()) {
            var ref = new CompoundTag();
            ref.putString("line", line);
            ref.putInt("node", node);
            ref.putInt("member", member);
            ref.putInt("array", array);
            refs.add(ref);
        }
        device.put("refs", refs);
        return device;
    }

    private static ListTag tags(String value) {
        var tags = new ListTag();
        tags.add(StringTag.valueOf(value));
        return tags;
    }
}
