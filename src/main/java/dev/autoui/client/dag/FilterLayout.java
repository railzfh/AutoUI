package dev.autoui.client.dag;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.world.entity.player.Inventory;

record FilterLayout(ScreenRectangle panel, ScreenRectangle drawer) {
    private static final int PANEL_HEIGHT = 140, DRAWER_HEIGHT = 94, GAP = 4;
    static final int PAD = 8, CELL = 19, COLUMNS = 8, GRID_TOP = 76, PAGE_SIZE = COLUMNS * 2;
    private static final int ENTRY_TOP = 42, ENTRY_BUTTON_SIZE = 18, ENTRY_BUTTONS = 3;
    private static final int INVENTORY_CELL = 18, INVENTORY_COLUMNS = 9;

    static FilterLayout calculate(int width, int height, boolean drawer, boolean jei) {
        int sidebar = drawer && jei ? Math.min(150, Math.max(0, width - 234)) : 0;
        int panelWidth = Math.min(270, width - sidebar - 8);
        int top = Math.max(0, (height - PANEL_HEIGHT - (drawer ? GAP + DRAWER_HEIGHT : 0)) / 2);
        int left = (width - sidebar - panelWidth) / 2;
        return new FilterLayout(new ScreenRectangle(left, top, panelWidth, PANEL_HEIGHT),
                drawer ? new ScreenRectangle(left, top + PANEL_HEIGHT + GAP, panelWidth, DRAWER_HEIGHT) : null);
    }

    ScreenRectangle selectorInput() {
        int left = panel.left() + PAD;
        return new ScreenRectangle(left, panel.top() + ENTRY_TOP, selectorButton(0).left() - left - GAP, ENTRY_BUTTON_SIZE);
    }

    ScreenRectangle selectorButton(int index) {
        int left = panel.right() - PAD + GAP - (ENTRY_BUTTONS - index) * (ENTRY_BUTTON_SIZE + GAP);
        return new ScreenRectangle(left, panel.top() + ENTRY_TOP, ENTRY_BUTTON_SIZE, ENTRY_BUTTON_SIZE);
    }

    ScreenRectangle selector(int tile) {
        return new ScreenRectangle(panel.left() + PAD + tile % COLUMNS * CELL,
                panel.top() + GRID_TOP + tile / COLUMNS * CELL, CELL - 1, CELL - 1);
    }

    ScreenRectangle ghost() {
        int left = panel.left() + PAD + COLUMNS * CELL + GAP;
        return new ScreenRectangle(left, panel.top() + GRID_TOP, panel.right() - PAD - left, CELL * 2 - 1);
    }

    ScreenRectangle inventory(int slot) {
        int left = drawer.left() + (drawer.width() - INVENTORY_COLUMNS * INVENTORY_CELL) / 2;
        int row = slot / INVENTORY_COLUMNS;
        int top = drawer.top() + 16 + (row == 0 ? INVENTORY_CELL * 3 + 4 : (row - 1) * INVENTORY_CELL);
        return new ScreenRectangle(left + slot % INVENTORY_COLUMNS * INVENTORY_CELL, top, INVENTORY_CELL, INVENTORY_CELL);
    }

    int inventorySlotAt(double x, double y) {
        if (drawer == null || !contains(drawer, x, y)) return -1;
        for (int slot = 0; slot < Inventory.INVENTORY_SIZE; slot++) {
            if (contains(inventory(slot), x, y)) return slot;
        }
        return -1;
    }

    static boolean contains(ScreenRectangle area, double x, double y) {
        return x >= area.left() && x < area.right() && y >= area.top() && y < area.bottom();
    }
}
