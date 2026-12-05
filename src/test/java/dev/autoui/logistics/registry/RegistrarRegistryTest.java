package dev.autoui.logistics.registry;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.autoui.logistics.registry.RegistrarClick.Kind.*;
import static dev.autoui.logistics.registry.RegistrarRegistry.GLOBAL;
import static org.junit.jupiter.api.Assertions.*;

class RegistrarRegistryTest {
    private static final String LINE = "line-1", OTHER_LINE = "line-2";
    private static final UUID OWNER = new UUID(0, 1), OTHER = new UUID(0, 2), ID = new UUID(0, 3);
    private static final ResourceLocation BARREL = ResourceLocation.withDefaultNamespace("barrel");
    private static final ResourceLocation CHEST = ResourceLocation.withDefaultNamespace("chest");

    @Test
    void clickMatrixRespectsDeleteAndRebindPrecedence() {
        assertEquals(REGISTER, RegistrarClick.choose(false, false, false, false));
        assertEquals(REGISTER_SNEAK, RegistrarClick.choose(false, false, false, true));
        assertEquals(RETAG, RegistrarClick.choose(false, false, true, false));
        assertEquals(UPDATE, RegistrarClick.choose(false, false, true, true));
        assertEquals(REBIND, RegistrarClick.choose(false, true, false, true));
        assertEquals(REBIND, RegistrarClick.choose(false, true, true, false));
        assertEquals(DELETE_HINT, RegistrarClick.choose(true, true, true, false));
        assertEquals(UNREGISTER, RegistrarClick.choose(true, true, true, true));
    }

    @Test
    void rejectsVerticalFrontChangesAndHeterogeneousTargetsBeforeWrites() {
        for (var kind : List.of(REGISTER, REGISTER_SNEAK, UPDATE, REBIND)) {
            assertEquals("horizontal_only", RegistrarClick.rejection(kind, Direction.UP, BARREL, BARREL));
            assertEquals("horizontal_only", RegistrarClick.rejection(kind, Direction.DOWN, BARREL, BARREL));
            assertEquals("type_mismatch", RegistrarClick.rejection(kind, Direction.EAST, CHEST, BARREL));
            assertNull(RegistrarClick.rejection(kind, Direction.WEST, BARREL, BARREL));
        }
        for (var kind : List.of(RETAG, DELETE_HINT, UNREGISTER)) {
            assertNull(RegistrarClick.rejection(kind, Direction.UP, CHEST, BARREL));
        }
    }

    @Test
    void onlyLiveIdentitiesReservePositionsAndRemovingALostEntryCannotReleaseAnotherOwner() {
        var registry = new RegistrarRegistry();
        var owner = registry.library(OWNER);
        var stranger = registry.library(OTHER);
        var original = device(ID, LINE, BlockPos.ZERO);
        owner.put(original);
        assertEquals(original, owner.at(BlockPos.ZERO).device());
        assertNull(stranger.device(ID));

        owner.put(original.withBinding(BlockPos.ZERO, Direction.NORTH, true));
        assertTrue(owner.device(ID).lost());
        assertTrue(registry.registrationsAt(BlockPos.ZERO).isEmpty());
        assertEquals(0, registry.activeCount());
        assertThrows(IllegalArgumentException.class, () -> stranger.put(device(ID, GLOBAL, BlockPos.ZERO)));
        stranger.put(device(OTHER, GLOBAL, BlockPos.ZERO));
        owner.put(original.withBinding(BlockPos.ZERO.east(), Direction.WEST, false));
        assertEquals(2, registry.activeCount());
        assertEquals(OTHER, stranger.at(BlockPos.ZERO).device().id());
        assertEquals(Direction.WEST, owner.device(ID).front());

        owner.put(owner.device(ID).withBinding(BlockPos.ZERO, Direction.NORTH, true));
        owner.remove(ID);
        assertEquals(OTHER, registry.nextActive().device().id());
    }

    @Test
    void twoLibrariesIndependentlyReserveTheSamePhysicalBuffer() {
        var registry = new RegistrarRegistry();
        var north = registry.library(OWNER);
        var south = registry.library(OTHER);
        var first = device(ID, GLOBAL, BlockPos.ZERO);
        var second = device(OTHER, LINE, BlockPos.ZERO);
        north.put(first);
        south.put(second);

        assertEquals(first, north.device(ID));
        assertEquals(second, south.device(OTHER));
        assertEquals(first, north.at(BlockPos.ZERO).device());
        assertEquals(second, south.at(BlockPos.ZERO).device());
        assertEquals(2, registry.activeCount());
        assertThrows(IllegalArgumentException.class, () -> north.put(device(new UUID(0, 4), LINE, BlockPos.ZERO)));
        north.destroy();
        assertNull(north.at(BlockPos.ZERO));
        assertEquals(List.of(south.at(BlockPos.ZERO)), registry.registrationsAt(BlockPos.ZERO));
        assertEquals(second, registry.nextActive().device());
    }

    @Test
    void ordinaryDevicesAreVisibleOnlyToTheirCanvasAndGlobalLostMustActuallyBeReferenced() {
        var ordinary = device(ID, LINE, BlockPos.ZERO);
        var global = device(ID, GLOBAL, BlockPos.ZERO).withBinding(BlockPos.ZERO, Direction.NORTH, true);
        assertTrue(RegistrarRegistry.visibleIn(ordinary, LINE, List.of()));
        assertFalse(RegistrarRegistry.visibleIn(ordinary, GLOBAL, List.of()));
        assertFalse(RegistrarRegistry.visibleIn(ordinary, OTHER_LINE, List.of()));
        assertTrue(RegistrarRegistry.visibleIn(global, GLOBAL, List.of()));
        assertFalse(RegistrarRegistry.visibleIn(global, LINE, List.of()));
        assertTrue(RegistrarRegistry.visibleIn(global, OTHER_LINE,
                List.of(new RegistrarRegistry.Ref(OTHER_LINE, 0, 0, -1))));
    }

    @Test
    void deletingOneScopesTagKeepsOtherScopeAssignmentsAndGlobalWhite() {
        var library = new RegistrarRegistry().library(OWNER);
        library.scope(LINE).createTag("cold");
        library.scope(GLOBAL).createTag("cold");
        library.put(device(ID, GLOBAL, BlockPos.ZERO).withTags(LINE, List.of("cold")).withTags(GLOBAL, List.of("cold")));
        library.scope(LINE).color(0x13B09A);
        assertThrows(IllegalArgumentException.class, () -> library.scope(GLOBAL).color(0x000000));
        library.deleteTag(LINE, "cold");
        assertEquals(Map.of(GLOBAL, List.of("cold")), library.device(ID).tags());
        assertEquals(0x13B09A, library.scope(LINE).color());
        assertEquals(0xFFFFFF, library.scope(GLOBAL).color());
    }

    @Test
    void fullDeleteBackupSurvivesReloadAndIsConsumedOnFirstOpen() {
        var library = new RegistrarRegistry().library(OWNER);
        library.scope(GLOBAL).createTag("feed");
        library.put(device(ID, GLOBAL, BlockPos.ZERO).withBinding(BlockPos.ZERO, Direction.NORTH, true));
        var config = library.config();
        config.select(GLOBAL);
        config.toggleTag("feed");
        config.rebind(ID);
        config.highlight(true);
        config.filter(RegistrarConfig.Filter.TAG, "feed");
        var saved = config.state();
        config.deleting(true);
        config.select(LINE);
        config.clear();
        config.deleting(true);

        var loaded = new RegistrarRegistry().library(OWNER);
        loaded.load(library.save(), Set.of(LINE));
        assertTrue(loaded.config().deleting());
        assertEquals(LINE, loaded.config().state().scope());
        loaded.config().opened();
        assertEquals(saved, loaded.config().state());
        assertFalse(loaded.config().deleting());
        loaded.config().clear();
        loaded.config().opened();
        assertFalse(loaded.config().state().highlight());
        assertEquals(RegistrarConfig.Filter.ALL, loaded.config().state().filter());
    }

    @Test
    void registryRoundTripsNamedArraysAndDoesNotImportRemovedCanvasIdentities() {
        var library = new RegistrarRegistry().library(OWNER);
        var scope = library.scope(LINE);
        int empty = scope.createArray("Empty").id();
        int fitted = scope.createArray("Machine bank").id();
        scope.bindArray(fitted, 1_000_000_007, BARREL);
        scope.createTag("feed");
        library.put(device(ID, LINE, BlockPos.ZERO).withTags(LINE, List.of("feed")));
        library.config().select(LINE);
        library.config().array(fitted);
        var tag = library.save();

        var loaded = new RegistrarRegistry().library(OWNER);
        loaded.load(tag, Set.of(LINE));
        assertEquals(library.device(ID), loaded.device(ID));
        assertEquals(-1, loaded.scope(LINE).array(empty).node());
        assertEquals(BARREL, loaded.scope(LINE).array(fitted).block());
        assertEquals(1_000_000_007, loaded.scope(LINE).array(fitted).node());
        assertEquals(fitted, loaded.config().state().array());
        assertThrows(IllegalArgumentException.class, () -> loaded.scope(LINE).bindArray(fitted, 1_000_000_007, CHEST));

        var removed = new RegistrarRegistry().library(OWNER);
        removed.load(tag, Set.of(OTHER_LINE));
        assertNull(removed.device(ID));
        assertTrue(removed.scope(OTHER_LINE).arrays().isEmpty());
    }

    @Test
    void oversizedImportedLibraryIsPreservedWithoutClaimingAPrefixOfItsPositions() {
        var original = new RegistrarRegistry().library(OWNER);
        original.put(device(ID, LINE, BlockPos.ZERO));
        var saved = original.save();
        var excessive = new CompoundTag();
        excessive.putByteArray("unrecognized", new byte[8 * 1024 * 1024]);
        saved.getList("devices", Tag.TAG_COMPOUND).add(excessive);

        var registry = new RegistrarRegistry();
        var loaded = registry.library(OWNER);
        loaded.load(saved, Set.of(LINE));
        assertFalse(loaded.storageAvailable());
        assertNull(loaded.device(ID));
        assertNull(loaded.at(BlockPos.ZERO));
        assertFalse(registry.hasDevice(ID));
        assertThrows(RegistrarRegistry.StorageLimitExceeded.class, () -> loaded.put(device(OTHER, LINE, BlockPos.ZERO)));
        assertEquals(saved, loaded.save());
    }

    @Test
    void authorizedSnapshotOmitsHiddenCoordinatesAndKeepsReferencesForLostEntries() {
        var library = new RegistrarRegistry().library(OWNER);
        library.put(device(ID, GLOBAL, BlockPos.ZERO).withBinding(BlockPos.ZERO, Direction.EAST, true));
        library.put(device(OTHER, OTHER_LINE, BlockPos.ZERO.east()));
        var state = RegistrarSnapshot.write(library, Map.of(LINE, "Main", OTHER_LINE, "Overflow"), LINE,
                ResourceLocation.withDefaultNamespace("overworld"), entry -> entry.id().equals(ID),
                entry -> List.of(new RegistrarRegistry.Ref(LINE, 1_000_000_001, 0, -1)));
        assertDoesNotThrow(() -> RegistrarSnapshot.validate(state));
        var visible = state.getList("devices", Tag.TAG_COMPOUND);
        assertEquals(1, visible.size());
        assertEquals(ID.toString(), visible.getCompound(0).getString("id"));
        assertEquals("LOST", visible.getCompound(0).getString("status"));
        assertEquals("east", visible.getCompound(0).getString("front"));
        var reference = visible.getCompound(0).getList("refs", Tag.TAG_COMPOUND).getCompound(0);
        assertEquals(LINE, reference.getString("line"));
        assertEquals(1_000_000_001, reference.getInt("node"));
        assertEquals(LINE, state.getString("scope"));
    }

    private static RegistrarRegistry.Device device(UUID id, String scope, BlockPos pos) {
        return new RegistrarRegistry.Device(id, scope, pos, Direction.NORTH, BARREL, false, Map.of());
    }
}
