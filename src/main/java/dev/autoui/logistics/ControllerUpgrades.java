package dev.autoui.logistics;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.autoui.AutoUi;
import dev.autoui.item.FactoryUpgrades;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.UUID;

/** Server-authoritative progression and the single physical range card of a controller. */
public final class ControllerUpgrades {
    public static final int MAX_SPEED = 4, MAX_THROUGHPUT = 3, MAX_ARRAY = 3;
    private static final DeferredRegister.DataComponents COMPONENTS =
            DeferredRegister.createDataComponents(Registries.DATA_COMPONENT_TYPE, AutoUi.ID);
    private static final ThreadLocal<Boolean> APPLYING = new ThreadLocal<>();
    static final DeferredHolder<DataComponentType<?>, DataComponentType<Levels>> LEVELS =
            COMPONENTS.registerComponentType("controller_levels", builder -> builder
                    .persistent(RecordCodecBuilder.create(instance -> instance.group(
                            Codec.intRange(0, MAX_SPEED).fieldOf("speed").forGetter(Levels::speed),
                            Codec.intRange(0, MAX_THROUGHPUT).fieldOf("throughput").forGetter(Levels::throughput),
                            Codec.intRange(0, MAX_ARRAY).fieldOf("array").forGetter(Levels::array)
                    ).apply(instance, Levels::new)))
                    .networkSynchronized(StreamCodec.composite(
                            ByteBufCodecs.VAR_INT, Levels::speed,
                            ByteBufCodecs.VAR_INT, Levels::throughput,
                            ByteBufCodecs.VAR_INT, Levels::array, Levels::new)));

    private ControllerUpgrades() {}

    static void register(IEventBus bus) { COMPONENTS.register(bus); }

    public record Levels(int speed, int throughput, int array) {
        public static final Levels ZERO = new Levels(0, 0, 0);

        public Levels {
            if (speed < 0 || speed > MAX_SPEED || throughput < 0 || throughput > MAX_THROUGHPUT
                    || array < 0 || array > MAX_ARRAY) throw new IllegalArgumentException("Invalid controller levels");
        }

        static Levels read(CompoundTag tag) {
            return new Levels(Math.clamp(tag.getInt("speed"), 0, MAX_SPEED),
                    Math.clamp(tag.getInt("throughput"), 0, MAX_THROUGHPUT),
                    Math.clamp(tag.getInt("array"), 0, MAX_ARRAY));
        }

        CompoundTag save() {
            var tag = new CompoundTag();
            tag.putInt("speed", speed);
            tag.putInt("throughput", throughput);
            tag.putInt("array", array);
            return tag;
        }

        private Levels next(Action action) {
            return switch (action) {
                case UPGRADE_SPEED -> speed == MAX_SPEED ? null : new Levels(speed + 1, throughput, array);
                case UPGRADE_THROUGHPUT -> throughput == MAX_THROUGHPUT ? null : new Levels(speed, throughput + 1, array);
                case UPGRADE_ARRAY -> array == MAX_ARRAY ? null : new Levels(speed, throughput, array + 1);
                default -> this;
            };
        }
    }

    public record State(Levels levels, int rangeTier, long revision) {}

    public enum Action { UPGRADE_SPEED, UPGRADE_THROUGHPUT, UPGRADE_ARRAY, INSTALL_T1, INSTALL_T2, REMOVE_CARD }

    public enum Result { APPLIED, DENIED, STALE, INVALID, MAX_LEVEL, NOT_ENOUGH_CHIPS, MISSING_CARD, INVENTORY_FULL }

    public static State state(ServerPlayer player) {
        if (!ControllerAccess.canAct(player) || !player.serverLevel().getServer().isSameThread()) return null;
        var graph = ControllerAccess.activeGraph(player);
        return graph.role().canRead() ? graph.owner().upgrades.state() : null;
    }

    public static Result apply(ServerPlayer player, UUID expectedHost, UUID expectedSession, long expectedRevision, Action action) {
        return apply(player, expectedHost, expectedSession, expectedRevision, FactoryServerConfig.published().revision(), action);
    }

    static Result apply(ServerPlayer player, UUID expectedHost, UUID expectedSession, long expectedRevision,
                        long quoteRevision, Action action) {
        if (!ControllerAccess.canAct(player) || !player.serverLevel().getServer().isSameThread()) return Result.DENIED;
        if (action == null) return Result.INVALID;
        if (APPLYING.get() != null) return Result.STALE;
        APPLYING.set(Boolean.TRUE);
        try {
            return applyCurrent(player, expectedHost, expectedSession, expectedRevision, quoteRevision, action);
        } finally {
            APPLYING.remove();
        }
    }

    private static Result applyCurrent(ServerPlayer player, UUID expectedHost, UUID expectedSession, long expectedRevision,
                                       long quoteRevision, Action action) {
        var session = ControllerSessions.get(player);
        if (session == null || !session.id.equals(expectedSession) || !session.host.hostId().equals(expectedHost)) return Result.STALE;
        var graph = ControllerAccess.activeGraph(player);
        if (ControllerSessions.get(player) != session) return Result.STALE;
        if (!graph.role().canWrite()) return Result.DENIED;
        var level = graph.scope().level();
        var entity = FactoryController.loaded(level, session.host.pos());
        var stored = graph.owner().upgrades;
        if (entity == null || ControllerLifecycle.capturing(level) || stored.revision != expectedRevision) return Result.STALE;
        if (stored.revision == Long.MAX_VALUE) return Result.INVALID;

        var oldLevels = stored.levels;
        var quote = FactoryServerConfig.published();
        if (quote.revision() != quoteRevision) return Result.STALE;
        var nextLevels = oldLevels.next(action);
        if (nextLevels == null) return Result.MAX_LEVEL;
        var nextCard = stored.card;
        var edit = new InventoryEdit(player.getInventory());
        if (nextLevels != oldLevels) {
            var balance = quote.balance();
            int chips = switch (action) {
                case UPGRADE_SPEED -> balance.speedCost(oldLevels.speed());
                case UPGRADE_THROUGHPUT -> balance.throughputCost(oldLevels.throughput());
                case UPGRADE_ARRAY -> balance.arrayCost(oldLevels.array());
                default -> throw new IllegalStateException("Not an upgrade track");
            };
            if (!edit.consume(chips)) return Result.NOT_ENOUGH_CHIPS;
        } else if (action == Action.REMOVE_CARD) {
            if (nextCard.isEmpty()) return Result.MISSING_CARD;
            if (!edit.returnCard(nextCard)) return Result.INVENTORY_FULL;
            nextCard = ItemStack.EMPTY;
        } else {
            var wanted = action == Action.INSTALL_T1 ? FactoryUpgrades.T1.get() : FactoryUpgrades.T2.get();
            if (nextCard.is(wanted)) return Result.INVALID;
            var swap = edit.swap(wanted, nextCard);
            if (swap.result() != Result.APPLIED) return swap.result();
            nextCard = swap.card();
        }

        // Permission providers may change the world or inventory. Commit only after the final callback.
        if (!graph.scope().anchorAvailable() || ControllerSessions.get(player) != session
                || ControllerLifecycle.capturing(level) || FactoryController.loaded(level, session.host.pos()) != entity
                || stored.revision != expectedRevision || quote != FactoryServerConfig.published()
                || !edit.current()) return Result.STALE;
        edit.commit();
        stored.levels = nextLevels;
        stored.card = nextCard;
        stored.revision++;
        graph.data().setDirty();
        ControllerAccess.refreshProfile(level, entity);
        return Result.APPLIED;
    }

    static final class Stored {
        private Levels levels = Levels.ZERO;
        private ItemStack card = ItemStack.EMPTY;
        private long revision;

        State state() { return new State(levels, tier(card), revision); }

        void seed(Levels initial) { levels = initial; }

        ItemStack takeCard() {
            var held = card;
            card = ItemStack.EMPTY;
            return held;
        }

        void load(CompoundTag tag, HolderLookup.Provider registries) {
            levels = Levels.read(tag);
            revision = Math.max(0, tag.getLong("revision"));
            var saved = ItemStack.parseOptional(registries, tag.getCompound("range_card"));
            card = saved.getCount() == 1 && tier(saved) != 0 ? saved : ItemStack.EMPTY;
        }

        CompoundTag save(HolderLookup.Provider registries) {
            var tag = levels.save();
            tag.putLong("revision", revision);
            if (!card.isEmpty()) tag.put("range_card", card.save(registries));
            return tag;
        }

        private static int tier(ItemStack stack) {
            if (stack.isEmpty()) return 0;
            if (stack.is(FactoryUpgrades.T1.get())) return 1;
            return stack.is(FactoryUpgrades.T2.get()) ? 2 : 0;
        }
    }

    private record CardSwap(Result result, ItemStack card) {}

    /** Plans against the vanilla hotbar and backpack, excluding armor, offhand, and container slots. */
    private static final class InventoryEdit {
        private final Inventory inventory;
        private final ItemStack[] before = new ItemStack[Inventory.INVENTORY_SIZE];
        private final ItemStack[] edits = new ItemStack[Inventory.INVENTORY_SIZE];

        InventoryEdit(Inventory inventory) {
            this.inventory = inventory;
            for (int slot = 0; slot < before.length; slot++) before[slot] = inventory.getItem(slot).copy();
        }

        boolean consume(int remaining) {
            for (int slot = 0; slot < before.length && remaining > 0; slot++) {
                var stack = before[slot];
                if (!stack.is(FactoryUpgrades.CHIP.get())) continue;
                int debit = Math.min(remaining, stack.getCount());
                edits[slot] = remainder(stack, debit);
                remaining -= debit;
            }
            return remaining == 0;
        }

        CardSwap swap(Item wanted, ItemStack outgoing) {
            boolean found = false;
            for (int slot = 0; slot < before.length; slot++) {
                var stack = before[slot];
                if (!stack.is(wanted)) continue;
                found = true;
                edits[slot] = remainder(stack, 1);
                if (returnCard(outgoing)) return new CardSwap(Result.APPLIED, stack.copyWithCount(1));
                edits[slot] = null;
            }
            return new CardSwap(found ? Result.INVENTORY_FULL : Result.MISSING_CARD, ItemStack.EMPTY);
        }

        private static ItemStack remainder(ItemStack stack, int debit) {
            return stack.getCount() == debit ? ItemStack.EMPTY : stack.copyWithCount(stack.getCount() - debit);
        }

        boolean returnCard(ItemStack card) {
            if (card.isEmpty()) return true;
            int empty = -1;
            for (int slot = 0; slot < before.length; slot++) {
                var stack = edits[slot] == null ? before[slot] : edits[slot];
                if (stack.isEmpty()) {
                    if (empty < 0) empty = slot;
                } else if (stack.isStackable() && ItemStack.isSameItemSameComponents(stack, card)
                        && stack.getCount() < Math.min(stack.getMaxStackSize(), inventory.getMaxStackSize())) {
                    edits[slot] = stack.copyWithCount(stack.getCount() + 1);
                    return true;
                }
            }
            if (empty < 0) return false;
            edits[empty] = card.copy();
            return true;
        }

        boolean current() {
            for (int slot = 0; slot < edits.length; slot++) {
                if (edits[slot] != null && !ItemStack.matches(before[slot], inventory.getItem(slot))) return false;
            }
            return true;
        }

        void commit() {
            for (int slot = 0; slot < edits.length; slot++) {
                if (edits[slot] != null) inventory.setItem(slot, edits[slot]);
            }
            inventory.setChanged();
        }
    }
}
