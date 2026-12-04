package dev.autoui.item;

import dev.autoui.AutoUi;
import dev.autoui.logistics.RegistrarSessions;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.HitResult;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.List;

@EventBusSubscriber(modid = AutoUi.ID)
public final class DeviceRegistrar extends Item {
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(AutoUi.ID);
    public static final DeferredItem<DeviceRegistrar> ITEM = ITEMS.registerItem("device_registrar",
            DeviceRegistrar::new, new Properties().stacksTo(1));

    private DeviceRegistrar(Properties properties) { super(properties); }

    public static void register(IEventBus bus) {
        ITEMS.register(bus);
        bus.addListener(DeviceRegistrar::populateToolsTab);
    }

    private static void populateToolsTab(BuildCreativeModeTabContentsEvent event) {
        if (event.getTabKey().equals(CreativeModeTabs.TOOLS_AND_UTILITIES)) event.accept(ITEM.get());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void useOnBlock(PlayerInteractEvent.RightClickBlock event) {
        var player = event.getEntity();
        var holding = event.getItemStack();
        boolean offhandReady = event.getHand() == InteractionHand.MAIN_HAND
                && player.getOffhandItem().is(ITEM.get());
        if (player.isSpectator() || event.getUseItem() == TriState.FALSE || !(holding.is(ITEM.get()) || offhandReady)) return;

        // Client consumption stops vanilla from falling through to item use; the hit packet still reaches the server.
        event.setCancellationResult(InteractionResult.sidedSuccess(event.getLevel().isClientSide()));
        event.setCanceled(true);
        if (player instanceof ServerPlayer server) {
            RegistrarSessions.click(server, event.getPos(), event.getHitVec().getDirection(), server.isShiftKeyDown());
        }
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        var stack = player.getItemInHand(hand);
        if (player instanceof ServerPlayer server && !server.isSpectator() && aimingAtAir(level, server)) {
            RegistrarSessions.open(server);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
    }

    private static boolean aimingAtAir(Level level, ServerPlayer player) {
        if (getPlayerPOVHitResult(level, player, ClipContext.Fluid.NONE).getType() != HitResult.Type.MISS) return false;
        var start = player.getEyePosition();
        double reach = player.entityInteractionRange();
        var ray = player.getViewVector(1.0F).scale(reach);
        return ProjectileUtil.getEntityHitResult(player, start, start.add(ray),
                player.getBoundingBox().expandTowards(ray).inflate(1),
                entity -> !entity.isSpectator() && entity.isPickable(), reach * reach) == null;
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("item.autoui.device_registrar.tooltip").withStyle(ChatFormatting.GRAY));
    }
}
