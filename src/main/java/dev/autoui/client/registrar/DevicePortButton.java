package dev.autoui.client.registrar;

import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.dag.DagText;
import dev.autoui.client.registrar.RegistrarLayout.Rect;
import dev.autoui.logistics.registry.RelativeFace;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import static dev.autoui.client.UiTheme.Color.*;

final class DevicePortButton extends Button {
    private static final int MENU_WIDTH = 14;
    private final Component face;
    private final Font font;
    private final UiTheme theme;
    private PortMode mode;
    private Runnable cycle, choose;
    private boolean selected;

    DevicePortButton(Rect box, RelativeFace face, Font font, UiTheme theme) {
        super(box.x(), box.y(), box.width(), box.height(), Component.empty(),
                button -> ((DevicePortButton) button).cycle.run(), DEFAULT_NARRATION);
        this.face = DagText.side(face.code());
        this.font = font;
        this.theme = theme;
    }

    void hide() { visible = active = false; }

    void show(PortMode mode, boolean selected, Runnable cycle, Runnable choose) {
        this.mode = mode;
        this.selected = selected;
        this.cycle = cycle;
        this.choose = choose;
        visible = true;
        active = cycle != null;
        var label = face.copy().append(" / ").append(mode.label());
        setMessage(label);
        setTooltip(Tooltip.create(choose == null ? label
                : label.copy().append("\n").append(Component.translatable("autoui.registrar.port.choose"))));
    }

    @Override public boolean mouseClicked(double x, double y, int button) {
        if (active && visible && choose != null && isMouseOver(x, y) && (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT
                || button == GLFW.GLFW_MOUSE_BUTTON_LEFT && x >= getX() + getWidth() - MENU_WIDTH)) {
            playDownSound(Minecraft.getInstance().getSoundManager());
            choose.run();
            return true;
        }
        return super.mouseClicked(x, y, button);
    }

    @Override public boolean keyPressed(int key, int scan, int modifiers) {
        boolean contextMenu = key == GLFW.GLFW_KEY_MENU || key == GLFW.GLFW_KEY_F10 && (modifiers & GLFW.GLFW_MOD_SHIFT) != 0;
        if (active && visible && choose != null && isFocused() && contextMenu) {
            choose.run();
            return true;
        }
        return super.keyPressed(key, scan, modifiers);
    }

    @Override protected void renderWidget(GuiGraphics graphics, int x, int y, float delta) {
        var p = new UiPainter(graphics, font);
        var tone = switch (mode) {
            case OFF -> MUTED;
            case INPUT -> ACCENT;
            case OUTPUT -> ENERGY;
            case BOTH -> SIGNAL;
        };
        boolean hover = active && isHoveredOrFocused();
        p.frame(getX(), getY(), getWidth(), getHeight(), 3,
                theme.get(hover || selected ? TEXT : mode == PortMode.OFF ? LINE : tone),
                theme.get(hover || selected ? HOVER : SURFACE));
        int textWidth = getWidth() - (choose == null ? 0 : MENU_WIDTH);
        text(p, face, 1, textWidth, theme.get(TEXT));
        text(p, mode.label(), 10, textWidth, theme.get(tone));
        if (choose != null) {
            int cx = getX() + getWidth() - MENU_WIDTH / 2, cy = getY() + getHeight() / 2;
            for (int i = 0; i < 3; i++) p.rect(cx - 2 + i, cy - 1 + i, 5 - 2 * i, 1, theme.get(MUTED));
        }
    }

    private void text(UiPainter p, Component label, int y, int width, int ink) {
        int inset = Math.max(3, (width - p.width(label, false)) / 2);
        p.textLine(label, getX() + inset, getY() + y, width - inset - 3, ink, false);
    }
}
