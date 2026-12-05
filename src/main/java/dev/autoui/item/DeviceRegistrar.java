package dev.autoui.item;

import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.HostRef;
import dev.autoui.logistics.ControllerAccess;
import dev.autoui.logistics.FactoryController;
import dev.autoui.logistics.RegistrarSessions;
import dev.autoui.logistics.registry.RegistrarNetwork;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceKey;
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
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.List;

@EventBusSubscriber(modid = AutoUi.ID)
public final class DeviceRegistrar extends Item {
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(AutoUi.ID);
    private static final DeferredRegister.DataComponents COMPONENTS =
            DeferredRegister.createDataComponents(Registries.DATA_COMPONENT_TYPE, AutoUi.ID);
    public static final DeferredHolder<DataComponentType<?>, DataComponentType<HostRef>> HOST =
            COMPONENTS.registerComponentType("registrar_host", builder -> builder
                    .persistent(RecordCodecBuilder.create(instance -> instance.group(
                            Level.RESOURCE_KEY_CODEC.fieldOf("dimension").forGetter(HostRef::dimension),
                            BlockPos.CODEC.fieldOf("pos").forGetter(HostRef::pos),
                            UUIDUtil.CODEC.fieldOf("controller").forGetter(HostRef::hostId)
                    ).apply(instance, HostRef::new)))
                    .networkSynchronized(StreamCodec.composite(
                            ResourceKey.streamCodec(Registries.DIMENSION), HostRef::dimension,
                            BlockPos.STREAM_CODEC, HostRef::pos, UUIDUtil.STREAM_CODEC, HostRef::hostId, HostRef::new)));
    public static final DeferredItem<DeviceRegistrar> ITEM = ITEMS.registerItem("device_registrar",
            DeviceRegistrar::new, new Properties().stacksTo(1));

    private DeviceRegistrar(Properties properties) { super(properties); }

    public static void register(IEventBus bus) {
        COMPONENTS.register(bus);
        ITEMS.register(bus);
        bus.addListener(DeviceRegistrar::populateToolsTab);
    }

    private static void populateToolsTab(BuildCreativeModeTabContentsEvent event) {
        if (event.getTabKey().equals(CreativeModeTabs.TOOLS_AND_UTILITIES)) event.accept(ITEM.get());
    }

    public static ItemStack held(Player player) {
        if (player.getMainHandItem().is(ITEM.get())) return player.getMainHandItem();
        return player.getOffhandItem().is(ITEM.get()) ? player.getOffhandItem() : ItemStack.EMPTY;
    }

    public static HostRef binding(ItemStack stack) {
        return stack.is(ITEM.get()) ? stack.get(HOST.get()) : null;
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void useOnBlock(PlayerInteractEvent.RightClickBlock event) {
        var actor = event.getEntity();
        if (actor.isSpectator() || event.getUseItem() == TriState.FALSE) return;
        var wand = held(actor);
        if (wand.isEmpty() || event.getHand() == InteractionHand.OFF_HAND && wand != event.getItemStack()) return;
        var level = event.getLevel();
        var pos = event.getPos();
        boolean controller = level.hasChunkAt(pos) && level.getBlockState(pos).getBlock() instanceof FactoryController;
        boolean sneak = actor.isShiftKeyDown();
        if (controller && !sneak) return;
        if (event.getHand() == InteractionHand.MAIN_HAND && wand == actor.getOffhandItem() && !controller) {
            var ref = binding(wand);
            if (ref == null || !level.dimension().equals(ref.dimension())) return;
            if (actor instanceof ServerPlayer player ? !ControllerAccess.boundGraph(player, ref).role().canWrite()
                    : !RegistrarNetwork.writableWand(ref)) return;
        }

        // Client consumption stops vanilla from falling through to item use; the hit packet still reaches the server.
        event.setCancellationResult(InteractionResult.sidedSuccess(level.isClientSide()));
        event.setCanceled(true);
        if (actor instanceof ServerPlayer server) {
            if (controller) RegistrarSessions.bind(server, wand, pos);
            else RegistrarSessions.click(server, pos, event.getHitVec().getDirection(), sneak);
        }
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        var stack = player.getItemInHand(hand);
        if (stack == held(player) && player instanceof ServerPlayer server && !server.isSpectator() && aimingAtAir(level, server)) {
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
        var host = binding(stack);
        if (host != null) {
            var pos = host.pos();
            tooltip.add(Component.translatable("autoui.registrar.bound_host", pos.getX(), pos.getY(), pos.getZ(),
                    host.dimension().location().toString()).withStyle(ChatFormatting.AQUA));
        }
    }
}
