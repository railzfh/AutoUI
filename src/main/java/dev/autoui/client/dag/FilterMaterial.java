package dev.autoui.client.dag;

import dev.autoui.client.UiTheme;
import dev.autoui.compat.mekanism.ChemicalFilterDisplay;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TooltipFlag;
import net.neoforged.neoforge.client.extensions.common.IClientFluidTypeExtensions;
import net.neoforged.neoforge.fluids.FluidStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static dev.autoui.client.dag.DagText.t;

final class FilterMaterial {
    private FilterMaterial() {}

    record Preview(String selector, ResourceLocation representative, int members, ItemStack item, FluidStack fluid,
                   ChemicalFilterDisplay.Info chemical) {
        boolean isLiteralMaterial() { return !selector.startsWith("#") && !isNamespace(selector); }

        void render(Minecraft minecraft, GuiGraphics graphics, UiTheme theme, int x, int y) {
            if (isNamespace(selector)) {
                boolean veto = selector.startsWith("!");
                var color = veto ? UiTheme.Color.ALERT : UiTheme.Color.ACCENT;
                graphics.drawCenteredString(minecraft.font, veto ? "!@" : "@", x + 8, y + 4, theme.get(color));
                return;
            }
            if (!item.isEmpty()) {
                graphics.renderFakeItem(item, x, y);
            } else if (!fluid.isEmpty()) {
                var properties = IClientFluidTypeExtensions.of(fluid.getFluid());
                if (!sprite(minecraft, graphics, properties.getStillTexture(fluid), properties.getTintColor(fluid), x, y)) {
                    graphics.renderFakeItem(Items.BUCKET.getDefaultInstance(), x, y);
                }
            } else if (chemical != null && chemical.id() != null) {
                if (!sprite(minecraft, graphics, chemical.icon(), chemical.tint(), x, y)) {
                    graphics.renderFakeItem(Items.GLASS_BOTTLE.getDefaultInstance(), x, y);
                }
            } else {
                graphics.renderFakeItem(Items.BARRIER.getDefaultInstance(), x, y);
            }
            if (selector.startsWith("#")) {
                var pose = graphics.pose();
                pose.pushPose();
                pose.translate(0, 0, 200);
                graphics.drawString(minecraft.font, "#", x + 10, y + 8, 0xfff0e6ab);
                pose.popPose();
            }
        }

        void tooltip(Minecraft minecraft, GuiGraphics graphics, int x, int y, Component action, boolean exact,
                     long amount, int tank) {
            var lines = new ArrayList<Component>();
            boolean tag = selector.startsWith("#");
            boolean namespace = isNamespace(selector);
            if (namespace) {
                lines.add(text(selector.startsWith("!") ? "namespace_veto_name" : "namespace_name", selector));
            } else if (tag) {
                lines.add(text("tag_name", selector));
                if (members >= 0) lines.add(text("tag_count", members).withStyle(ChatFormatting.GRAY));
                if (representative != null) lines.add(text("tag_representative").withStyle(ChatFormatting.GRAY));
            }
            if (!item.isEmpty()) lines.addAll(Screen.getTooltipFromItem(minecraft, item));
            else if (!fluid.isEmpty()) lines.add(fluid.getHoverName());
            else if (chemical != null) lines.addAll(chemical.tooltip());
            if (representative != null && (item.isEmpty() || !minecraft.options.advancedItemTooltips)) {
                lines.add(Component.literal(representative.toString()).withStyle(ChatFormatting.DARK_GRAY));
            } else if (!namespace && representative == null && members < 0) {
                if (!tag) lines.add(Component.literal(selector));
                lines.add(text("unavailable_material").withStyle(ChatFormatting.GRAY));
            }
            if (tank >= 0) lines.add(text("inventory_tank", tank + 1, amount).withStyle(ChatFormatting.GRAY));
            if (exact && !fluid.isEmpty()) {
                var patch = fluid.getComponentsPatch();
                lines.add(text(patch.isEmpty() ? "sample_no_components" : "sample_components", patch.size())
                        .withStyle(ChatFormatting.GRAY));
                patch.entrySet().stream().map(entry -> BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(entry.getKey()))
                        .filter(java.util.Objects::nonNull).sorted().limit(12)
                        .forEach(key -> lines.add(Component.literal(key.toString()).withStyle(ChatFormatting.DARK_GRAY)));
            }
            if (action != null) lines.add(action.copy().withStyle(ChatFormatting.GRAY));
            graphics.renderTooltip(minecraft.font, lines, item.isEmpty() ? Optional.empty() : item.getTooltipImage(), item, x, y);
        }
    }

    static Preview preview(Minecraft minecraft, MediaType media, String selector, DataComponentPatch patch, long amount) {
        if (isNamespace(selector)) return new Preview(selector, null, -1, ItemStack.EMPTY, FluidStack.EMPTY, null);
        boolean tag = selector.startsWith("#");
        var id = ResourceLocation.parse(tag ? selector.substring(1) : selector);
        return switch (media) {
            case ITEM -> {
                var match = representative(BuiltInRegistries.ITEM, id, tag);
                var stack = match.holder() == null ? ItemStack.EMPTY : new ItemStack(match.holder());
                if (!stack.isEmpty()) stack.applyComponents(patch);
                yield new Preview(selector, key(match.holder()), match.members(), stack, FluidStack.EMPTY, null);
            }
            case FLUID -> {
                var match = representative(BuiltInRegistries.FLUID, id, tag);
                var stack = match.holder() == null ? FluidStack.EMPTY
                        : new FluidStack(match.holder().value(), (int) Math.clamp(amount, 1, Integer.MAX_VALUE));
                if (!stack.isEmpty()) stack.applyComponents(patch);
                yield new Preview(selector, key(match.holder()), match.members(), ItemStack.EMPTY, stack, null);
            }
            case CHEMICAL -> {
                var info = ChemicalFilterDisplay.describe(id, tag, amount, Item.TooltipContext.of(minecraft.level),
                        minecraft.options.advancedItemTooltips ? TooltipFlag.ADVANCED : TooltipFlag.NORMAL);
                yield new Preview(selector, info == null ? null : info.id(), info == null ? -1 : info.members(),
                        ItemStack.EMPTY, FluidStack.EMPTY, info);
            }
            case ENERGY -> new Preview(selector, null, -1, ItemStack.EMPTY, FluidStack.EMPTY, null);
        };
    }

    private static boolean isNamespace(String selector) { return selector.startsWith("@") || selector.startsWith("!@"); }

    static List<String> tags(MediaType media, ResourceLocation id) {
        var tags = switch (media) {
            case ITEM -> BuiltInRegistries.ITEM.getHolder(id).stream().flatMap(Holder::tags).map(TagKey::location).toList();
            case FLUID -> BuiltInRegistries.FLUID.getHolder(id).stream().flatMap(Holder::tags).map(TagKey::location).toList();
            case CHEMICAL -> ChemicalFilterDisplay.tags(id);
            case ENERGY -> List.<ResourceLocation>of();
        };
        return tags.stream().map(tag -> "#" + tag).sorted().toList();
    }

    private static boolean sprite(Minecraft minecraft, GuiGraphics g, ResourceLocation id, int tint, int x, int y) {
        if (id == null) return false;
        var sprite = minecraft.getTextureAtlas(TextureAtlas.LOCATION_BLOCKS).apply(id);
        if (sprite == null || MissingTextureAtlasSprite.getLocation().equals(sprite.contents().name())) return false;
        float alpha = (tint >>> 24) / 255f;
        g.blit(x, y, 1, 16, 16, sprite, ((tint >> 16) & 255) / 255f, ((tint >> 8) & 255) / 255f,
                (tint & 255) / 255f, alpha == 0 ? 1 : alpha);
        return true;
    }

    private record Match<T>(Holder<T> holder, int members) {}

    private static <T> Match<T> representative(Registry<T> registry, ResourceLocation id, boolean tag) {
        if (!tag) return new Match<>(registry.getHolder(id).orElse(null), -1);
        var set = registry.getTag(TagKey.create(registry.key(), id)).orElse(null);
        return set == null ? new Match<>(null, -1) : new Match<>(set.size() == 0 ? null : set.get(0), set.size());
    }

    private static ResourceLocation key(Holder<?> holder) {
        return holder == null ? null : holder.unwrapKey().orElseThrow().location();
    }

    private static net.minecraft.network.chat.MutableComponent text(String name, Object... args) {
        return t("advanced_filter." + name, args);
    }
}
