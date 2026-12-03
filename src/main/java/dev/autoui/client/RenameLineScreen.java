package dev.autoui.client;

import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.LineSelection.NameValidity;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import static dev.autoui.client.UiTheme.Color.*;

final class RenameLineScreen extends Screen {
    private final Screen parent;
    private final UiTheme theme;
    private final String lineId;
    private String draft;
    private Button save;
    private int left, top, panelWidth;

    RenameLineScreen(Screen parent, UiTheme theme, LineSelection line) {
        super(t("title"));
        this.parent = parent;
        this.theme = theme;
        lineId = line.id();
        draft = line.name();
    }

    @Override
    protected void init() {
        panelWidth = Math.min(width - 24, 350);
        left = (width - panelWidth) / 2;
        top = Math.max(8, (height - 128) / 2);
        var input = addRenderableWidget(new EditBox(font, left + 14, top + 40, panelWidth - 28, 20, t("label")));
        input.setMaxLength(LineSelection.MAX_NAME_LENGTH);
        input.setValue(draft);
        input.setResponder(value -> {
            draft = value;
            updateSave();
        });
        save = addRenderableWidget(Button.builder(t("save"), b -> saveName())
                .bounds(left + panelWidth - 168, top + 91, 74, 20).build());
        addRenderableWidget(Button.builder(t("cancel"), b -> onClose())
                .bounds(left + panelWidth - 88, top + 91, 74, 20).build());
        setInitialFocus(input);
        updateSave();
    }

    @Override
    public boolean isPauseScreen() { return false; }

    @Override
    public void onClose() { minecraft.setScreen(parent); }

    @Override
    public void tick() { updateSave(); }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
            saveName();
        } else {
            super.keyPressed(key, scanCode, modifiers);
        }
        // Allow EditBox and screen navigation, but don't pass unused keys to global handlers.
        return true;
    }

    @Override
    public boolean keyReleased(int key, int scanCode, int modifiers) {
        super.keyReleased(key, scanCode, modifiers);
        return true;
    }

    private boolean currentLine() {
        var snapshot = LiveLineNetwork.snapshot();
        return snapshot != null && lineId.equals(snapshot.lineId()) && AutoUiClient.canRenameLine();
    }

    private void updateSave() {
        save.active = currentLine() && LineSelection.validateDraft(draft) == NameValidity.VALID;
    }

    private void saveName() {
        updateSave();
        if (!save.active) return;
        AutoUiClient.renameLine(lineId, draft);
        onClose();
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        // Render only this screen while editing the name.
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        var p = new UiPainter(graphics, font);
        p.rect(0, 0, width, height, theme.get(BACKGROUND));
        p.frame(left, top, panelWidth, 128, 8, theme.get(LINE), theme.get(PANEL));
        p.text(getTitle(), left + 14, top + 13, theme.get(TEXT), true);
        p.text(t("label"), left + 14, top + 28, theme.get(MUTED), false);
        var message = !currentLine() ? Component.translatable("autoui.live.feedback.line_changed")
                : switch (LineSelection.validateDraft(draft)) {
                    case VALID -> t("limit", LineSelection.MAX_NAME_LENGTH);
                    case EMPTY -> t("empty");
                    case INVALID -> t("invalid");
                };
        p.textLine(message, left + 14, top + 67, panelWidth - 28, theme.get(save.active ? MUTED : ALERT), false);
        super.render(graphics, mouseX, mouseY, delta);
    }

    private static Component t(String key, Object... args) {
        return Component.translatable("autoui.live.rename." + key, args);
    }
}
