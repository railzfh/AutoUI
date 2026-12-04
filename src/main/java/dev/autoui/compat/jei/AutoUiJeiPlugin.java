package dev.autoui.compat.jei;

import dev.autoui.AutoUi;
import dev.autoui.client.dag.AdvancedFilterScreen;
import dev.autoui.compat.mekanism.ChemicalFilterDisplay;
import dev.autoui.logistics.dag.MediaType;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.constants.VanillaTypes;
import mezz.jei.api.gui.handlers.IGhostIngredientHandler;
import mezz.jei.api.gui.handlers.IGuiProperties;
import mezz.jei.api.ingredients.ITypedIngredient;
import mezz.jei.api.neoforge.NeoForgeTypes;
import mezz.jei.api.registration.IGuiHandlerRegistration;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;

import java.util.List;

/** Loaded by JEI's annotation discovery only. Core screens never link to this class. */
@JeiPlugin
public final class AutoUiJeiPlugin implements IModPlugin {
    @Override public ResourceLocation getPluginUid() { return ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "filters"); }

    @Override
    public void registerGuiHandlers(IGuiHandlerRegistration registration) {
        registration.addGuiScreenHandler(AdvancedFilterScreen.class, screen -> {
            var bounds = screen.jeiBounds();
            return bounds == null ? null : new FilterProperties(bounds, screen.width, screen.height);
        });
        registration.addGhostIngredientHandler(AdvancedFilterScreen.class, new FilterGhostHandler());
    }

    private record FilterProperties(ScreenRectangle bounds, int screenWidth, int screenHeight) implements IGuiProperties {
        @Override public Class<? extends Screen> screenClass() { return AdvancedFilterScreen.class; }
        @Override public int guiLeft() { return bounds.left(); }
        @Override public int guiTop() { return bounds.top(); }
        @Override public int guiXSize() { return bounds.width(); }
        @Override public int guiYSize() { return bounds.height(); }
    }

    private record Material(MediaType media, ResourceLocation id) {
        static Material read(ITypedIngredient<?> typed, Object ingredient) {
            if (typed.getType() == VanillaTypes.ITEM_STACK && ingredient instanceof ItemStack item) {
                return item.isEmpty() ? null : new Material(MediaType.ITEM, BuiltInRegistries.ITEM.getKey(item.getItem()));
            }
            if (typed.getType() == NeoForgeTypes.FLUID_STACK && ingredient instanceof FluidStack fluid) {
                return fluid.isEmpty() ? null : new Material(MediaType.FLUID, BuiltInRegistries.FLUID.getKey(fluid.getFluid()));
            }
            var id = ChemicalFilterDisplay.ingredientId(ingredient);
            return id == null ? null : new Material(MediaType.CHEMICAL, id);
        }
    }

    private static final class FilterGhostHandler implements IGhostIngredientHandler<AdvancedFilterScreen> {
        @Override
        public <I> List<Target<I>> getTargetsTyped(AdvancedFilterScreen screen, ITypedIngredient<I> ingredient, boolean drag) {
            var material = Material.read(ingredient, ingredient.getIngredient());
            if (material == null) return List.of();
            var target = screen.ghostTarget(material.media(), material.id().toString());
            if (target == null) return List.of();
            return List.of(new Target<>() {
                @Override public Rect2i getArea() {
                    return new Rect2i(target.left(), target.top(), target.width(), target.height());
                }

                @Override public void accept(I dropped) {
                    var actual = Material.read(ingredient, dropped);
                    if (material.equals(actual) && target.equals(screen.ghostTarget(material.media(), material.id().toString()))) {
                        screen.acceptGhost(material.media(), material.id().toString());
                    }
                }
            });
        }

        @Override public void onComplete() {}
    }
}
