package dev.autoui.client.registrar;

import dev.autoui.client.highlight.WorldDeviceMark;
import dev.autoui.logistics.registry.RegistrarSnapshot;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.autoui.logistics.dag.MediaType.*;
import static org.junit.jupiter.api.Assertions.*;

class RegistrarViewTest {
    static final String LINE = "line-1", OTHER = "line-2", WORLD = "minecraft:overworld";

    @BeforeAll
    static void bootstrap() {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void worldFiltersIncludeLostByOwnershipReferencesAndScopedTagsOnlyInThisDimension() {
        assertEquals(List.of(1, 2, 3, 4, 6, 7, 8), targets("ALL", "", LINE));
        assertEquals(List.of(1, 2, 4, 8), targets("CANVAS", "", "GLOBAL"));
        assertEquals(List.of(2, 3, 4, 6), targets("GLOBAL", "", LINE));
        assertEquals(List.of(2, 4), targets("ARRAY", "5", LINE));
        assertEquals(List.of(6, 7), targets("ARRAY", "5", OTHER));
        assertEquals(List.of(1, 2, 4, 8), targets("TAG", "Input", LINE));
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
        var marks = reopened.worldMarks(WORLD, LINE);
        assertEquals(List.of("1", "2", "3", "7"), marks.stream().filter(mark -> !mark.lost()).map(WorldDeviceMark::id).toList());
        assertTrue(marks.stream().noneMatch(WorldDeviceMark::inspection));
        assertEquals(List.of("4", "6", "8"), marks.stream().filter(WorldDeviceMark::lost).map(WorldDeviceMark::id).toList());
    }

    @Test
    void canvasReferenceSelectionAndColorRespectOwnerScope() {
        var snapshot = RegistrarView.read(snapshot("CANVAS", "", LINE));
        assertEquals("2", snapshot.binding(LINE, 0, 1).id());
        assertNull(snapshot.binding(OTHER, 0, 1));
        var marks = snapshot.worldMarks(WORLD, LINE);
        assertEquals(0xFF5010, mark(marks, "1").rgb());
        assertEquals(0xFFFFFF, mark(marks, "2").rgb());
        assertEquals(Direction.NORTH, mark(marks, "1").front());
        assertTrue(mark(marks, "4").lost());
        assertTrue(mark(marks, "4").inspection());
        assertFalse(mark(marks, "7").inspection());
        assertEquals("Input lanes", snapshot.scope(LINE).arrays().getFirst().name());
        assertEquals("Input lanes", snapshot.arrayNames(LINE).get(0));
        assertEquals("Other lanes", snapshot.arrayNames(OTHER).get(1));
    }

    @Test
    void nodeLocationTreatsMemberZeroAsThePrimaryAndMinusOneAsTheGroup() {
        var data = snapshot("ALL", "", LINE);
        var devices = data.getList("devices", Tag.TAG_COMPOUND);
        var lost = devices.getCompound(3);
        var slot = lost.getList("refs", Tag.TAG_COMPOUND).getCompound(0);
        slot.putInt("node", 0);
        slot.putInt("member", 4);
        devices.remove(3);
        devices.addFirst(lost);
        var view = RegistrarView.read(data);
        var group = view.locateMarks(LINE, 0, -1);
        assertEquals(List.of("1", "2", "4"), group.stream().map(WorldDeviceMark::id).toList());
        assertTrue(group.getLast().lost());
        assertTrue(group.stream().noneMatch(WorldDeviceMark::inspection));
        assertEquals(List.of(group.getFirst()), view.locateMarks(LINE, 0, 0));
        assertEquals(List.of(group.get(1)), view.locateMarks(LINE, 0, 1));
        assertEquals("6", view.locateMarks(OTHER, 0, 0).getFirst().id());
        assertTrue(view.locateMarks(LINE, 0, 3).isEmpty());
        assertTrue(view.locateMarks(LINE, 0, -2).isEmpty());
    }

    @Test
    void hudMatchesOnlyTheLiveRegisteredBlockAndTracksARebind() {
        var data = snapshot("ALL", "", LINE);
        data.putBoolean("highlight", false);
        var before = RegistrarView.read(data);
        var chest = ResourceLocation.withDefaultNamespace("chest");
        assertEquals(LINE, before.hudDevice(WORLD, at(1), chest, LINE).ownerName());
        assertNull(before.hudDevice(WORLD, at(1), ResourceLocation.withDefaultNamespace("barrel"), LINE));
        assertNull(before.hudDevice("minecraft:the_nether", at(1), chest, LINE));
        assertNull(before.hudDevice(WORLD, at(4), chest, LINE));
        assertNull(before.hudDevice(WORLD, at(9), chest, LINE));

        var devices = data.getList("devices", Tag.TAG_COMPOUND);
        devices.getCompound(0).putLong("pos", at(9).asLong());
        var after = RegistrarView.read(data);
        assertNull(after.hudDevice(WORLD, at(1), chest, LINE));
        assertNotNull(after.hudDevice(WORLD, at(9), chest, LINE));
        assertEquals(at(9), after.locateMarks(LINE, 0, 0).getFirst().pos());
    }

    @Test
    void aLostBindingAtTheSamePositionCannotShadowTheLiveDevice() {
        var data = snapshot("ALL", "", LINE);
        var old = data.getList("devices", Tag.TAG_COMPOUND).getCompound(7);
        old.putLong("pos", at(2).asLong());
        var view = RegistrarView.read(data);

        var hud = view.hudDevice(WORLD, at(2), ResourceLocation.withDefaultNamespace("chest"), LINE);
        assertNotNull(hud);
        assertTrue(hud.global(), "Jade sees the current machine, not the old canvas binding");
        var mark = view.locateMarks(LINE, 2, 0).getFirst();
        assertEquals("8", mark.id());
        assertEquals(at(2), mark.pos());
        assertTrue(mark.lost(), "the old binding remains independently locatable");
        assertEquals(mark, view.locateLost("8").mark());
        assertNull(view.locateLost("2"));
    }

    @Test
    void lostLocationKeepsTheScopedDeviceIdentitySeparateFromItsSavedPosition() {
        var view = RegistrarView.read(snapshot("ALL", "", LINE));
        var location = view.locateLost("8");

        assertEquals(at(8), location.mark().pos());
        assertEquals(Component.translatable("autoui.registrar.bound_scope", Component.literal(LINE),
                Component.translatable("autoui.registrar.device_lost", Component.translatable("block.minecraft.chest"))),
                location.label());
    }

    @Test
    void canvasLibraryIncludesUnreferencedLocalAndGlobalDevicesButNotAnotherPrivateLibrary() {
        var data = snapshot("ALL", "", LINE);
        var devices = data.getList("devices", Tag.TAG_COMPOUND);
        devices.add(device(9, LINE, WORLD, "ACTIVE", "", 0, 0, -1, LINE));
        var view = RegistrarView.read(data);

        assertEquals(List.of("1", "8", "9", "2", "3", "4", "5", "6"), view.library(LINE).stream()
                .map(RegistrarView.Device::id).toList());
        assertTrue(view.device("2").referencedBy(LINE));
        assertFalse(view.device("3").referencedBy(LINE));
        assertFalse(view.device("9").referencedBy(LINE));
    }

    @Test
    void eachMediaAndRelativeFaceReadsItsOwnAuthorityFromTheDeviceRow() {
        var data = snapshot("ALL", "", LINE);
        var ports = new byte[24];
        ports[0] = 1; // Items, front.
        ports[8] = 2; // Fluid, left.
        ports[23] = 3; // Chemical, down.
        data.getList("devices", Tag.TAG_COMPOUND).getCompound(0).putByteArray("ports", ports);
        var view = RegistrarView.read(data);
        var device = view.device("1");

        assertEquals(PortMode.INPUT, device.mode(ITEM, RelativeFace.FRONT));
        assertEquals(PortMode.OUTPUT, device.mode(FLUID, RelativeFace.LEFT));
        assertEquals(PortMode.BOTH, device.mode(CHEMICAL, RelativeFace.DOWN));
        assertEquals(PortMode.OFF, device.mode(ENERGY, RelativeFace.LEFT));
        assertEquals(PortMode.OFF, view.device("2").mode(ITEM, RelativeFace.FRONT));
    }

    @Test
    void hudIncludesGlobalAndReferencedCanvasTagsWithoutRepeatingOrLeakingThemAcrossCanvases() {
        var data = snapshot("ALL", "", LINE);
        var shared = data.getList("devices", Tag.TAG_COMPOUND).getCompound(1);
        shared.getCompound("tags").put("GLOBAL", tags("Buffer", "Input"));
        shared.getCompound("tags").put(LINE, tags("Input", "Feed"));
        shared.getCompound("tags").put(OTHER, tags("Private output"));
        var view = RegistrarView.read(data);
        var chest = ResourceLocation.withDefaultNamespace("chest");
        var hud = view.hudDevice(WORLD, at(2), chest, LINE);
        assertTrue(hud.global());
        assertEquals(0xFFFFFF, hud.rgb());
        assertEquals("Input lanes", hud.arrayName());
        assertEquals(List.of("Buffer", "Input", "Feed"), hud.tags());

        var other = view.hudDevice(WORLD, at(2), chest, OTHER);
        assertEquals(List.of("Buffer", "Input"), other.tags());
        assertNull(other.arrayName());
        var owned = view.hudDevice(WORLD, at(7), chest, LINE);
        assertFalse(owned.global());
        assertEquals(0x9010FF, owned.rgb());
        assertEquals("Other lanes", owned.arrayName());
        assertEquals(List.of("Input"), owned.tags());
    }

    @Test
    void emptySnapshotsRemoveTheAuthorizedView() {
        assertNull(RegistrarView.read(RegistrarSnapshot.empty()));
    }

    private static WorldDeviceMark mark(List<WorldDeviceMark> marks, String id) {
        return marks.stream().filter(mark -> mark.id().equals(id)).findFirst().orElseThrow();
    }

    private static List<Integer> targets(String filter, String value, String scope) {
        return RegistrarView.read(snapshot(filter, value, scope)).worldMarks(WORLD, LINE).stream()
                .filter(WorldDeviceMark::inspection).map(device -> device.pos().getX()).toList();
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
        device.putLong("pos", at(x).asLong());
        device.putString("front", "north");
        device.putString("block", "minecraft:chest");
        device.putString("status", status);
        device.putByteArray("ports", new byte[24]);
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

    private static BlockPos at(int x) { return new BlockPos(x, 64, 0); }

    private static ListTag tags(String... values) {
        var tags = new ListTag();
        for (var value : values) tags.add(StringTag.valueOf(value));
        return tags;
    }
}
