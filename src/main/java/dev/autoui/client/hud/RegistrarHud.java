package dev.autoui.client.hud;

import dev.autoui.AutoUi;
import dev.autoui.client.UiPainter;
import dev.autoui.client.UiTheme;
import dev.autoui.client.registrar.RegistrarClient;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RenderGuiEvent;

import java.util.ArrayList;

import static dev.autoui.client.UiTheme.Color.*;

@EventBusSubscriber(modid = AutoUi.ID, value = Dist.CLIENT)
public final class RegistrarHud {
    private static final int PAD = 6, SWATCH = 7, SWATCH_GAP = 4;
    private static UiTheme theme;

    private RegistrarHud() {}

    @SubscribeEvent
    public static void render(RenderGuiEvent.Post event) {
        var client = Minecraft.getInstance();
        if (client.screen != null || client.getOverlay() != null) {
            // Screens can change the preference; the loading overlay can replace theme resources.
            theme = null;
            return;
        }
        var device = RegistrarClient.hudDevice(client);
        if (device == null) return;
        var graphics = event.getGuiGraphics();
        int screenWidth = graphics.guiWidth(), screenHeight = graphics.guiHeight();
        int contentLimit = RegistrarHudLayout.widthLimit(screenWidth) - 2 * PAD;
        if (contentLimit < 30) return;

        if (theme == null) {
            var themes = UiTheme.available(client.getResourceManager());
            var preferred = UiTheme.preferred();
            theme = themes.stream().filter(option -> option.id().equals(preferred)).findFirst().orElse(themes.getFirst());
        }
        var painter = new UiPainter(graphics, client.font);
        var title = BuiltInRegistries.BLOCK.getOptional(device.block()).<Component>map(block -> block.getName())
                .orElseGet(() -> Component.literal(device.block().toString()));
        var owner = device.global() ? Component.translatable("autoui.registrar.scope.global") : Component.literal(device.ownerName());
        int ownerInset = SWATCH + SWATCH_GAP;
        int contentWidth = Math.max(painter.width(title, true), ownerInset + painter.width(owner, false));
        var details = new ArrayList<Component>();
        if (device.arrayName() != null) details.add(Component.translatable("autoui.registrar.hud.array", device.arrayName()));
        var tags = RegistrarHudLayout.tags(device.tags(), contentLimit, text -> painter.width(Component.literal(text), false));
        for (var line : tags.lines()) details.add(Component.literal(line));
        if (tags.hidden() > 0) details.add(Component.translatable("autoui.registrar.hud.more_tags", tags.hidden()));
        for (var row : details) contentWidth = Math.max(contentWidth, painter.width(row, false));

        int rowHeight = client.font.lineHeight + 3;
        int height = 2 * PAD + 2 * rowHeight + details.size() * rowHeight;
        var box = RegistrarHudLayout.place(screenWidth, screenHeight, contentWidth + 2 * PAD, height,
                ModList.get().isLoaded("jade"));
        if (box.height() < height) return;

        int x = box.x() + PAD, y = box.y() + PAD, width = box.width() - 2 * PAD;
        var poses = graphics.pose();
        poses.pushPose();
        try {
            poses.translate(0, 0, 200);
            painter.frame(box.x(), box.y(), box.width(), box.height(), 5, theme.get(LINE), theme.get(PANEL));
            painter.textLine(title, x, y, width, theme.get(TEXT), true);
            y += rowHeight;
            painter.frame(x, y + 1, SWATCH, SWATCH, 4, theme.get(MUTED), 0xFF000000 | device.rgb());
            painter.textLine(owner, x + ownerInset, y, width - ownerInset, theme.get(TEXT), false);
            for (var row : details) {
                y += rowHeight;
                painter.textLine(row, x, y, width, theme.get(MUTED), false);
            }
        } finally {
            poses.popPose();
        }
    }
}
