package dev.autoui.client.dag;

import dev.autoui.compat.mekanism.ChemicalFilterDisplay;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FilterLayoutTest {
    @Test
    void coreFilterScreenLinksOnTheClasspathWithoutOptionalMods() throws ClassNotFoundException {
        var loader = getClass().getClassLoader();
        assertThrows(ClassNotFoundException.class, () -> Class.forName("mezz.jei.api.IModPlugin", false, loader));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("mekanism.api.chemical.ChemicalStack", false, loader));
        var screen = Class.forName("dev.autoui.client.dag.AdvancedFilterScreen", false, loader);
        assertDoesNotThrow(screen::getDeclaredMethods);
        assertNull(ChemicalFilterDisplay.ingredientId(new Object()));
    }

    @Test
    void inventoryDrawerUsesRealSlotNumbersAndFitsAtMinimumGuiScaleWithJei() {
        var closed = FilterLayout.calculate(320, 240, false, true);
        var open = FilterLayout.calculate(320, 240, true, true);
        assertNull(closed.drawer());
        assertNotNull(open.drawer());
        assertTrue(open.panel().left() >= 0 && open.panel().top() >= 0);
        assertTrue(open.drawer().bottom() <= 240);
        assertTrue(open.panel().right() <= 250);
        assertFalse(open.panel().overlaps(open.drawer()));
        assertTrue(open.panel().containsPoint(open.ghost().right() - 1, open.ghost().bottom() - 1));

        for (int slot = 0; slot < 36; slot++) {
            var bounds = open.inventory(slot);
            assertEquals(slot, open.inventorySlotAt(bounds.left() + 8, bounds.top() + 8));
        }
        assertTrue(open.inventory(9).top() < open.inventory(0).top());
        assertEquals(-1, open.inventorySlotAt(open.drawer().left(), open.drawer().top()));
        assertEquals(-1, closed.inventorySlotAt(open.inventory(0).left(), open.inventory(0).top()));
    }

    @Test
    void namespaceShortcutAndEntryStayWithinTheNarrowPanelWithOrWithoutJei() {
        for (boolean jei : new boolean[]{false, true}) {
            var layout = FilterLayout.calculate(320, 240, true, jei);
            var input = layout.selectorInput();
            assertTrue(input.width() >= 140);
            for (int button = 0; button < 3; button++) {
                var bounds = layout.selectorButton(button);
                assertTrue(layout.panel().containsPoint(bounds.right() - 1, bounds.bottom() - 1));
                assertFalse(input.overlaps(bounds));
                if (button > 0) assertFalse(bounds.overlaps(layout.selectorButton(button - 1)));
            }
        }
    }
}
