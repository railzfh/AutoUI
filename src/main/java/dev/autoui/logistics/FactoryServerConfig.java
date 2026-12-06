package dev.autoui.logistics;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.util.List;
import java.util.stream.IntStream;

/** Server-config callbacks only publish data. World access and recalculation stay on the server thread. */
public final class FactoryServerConfig {
    public static final ModConfigSpec SPEC;
    private static final List<ModConfigSpec.IntValue> SPEED, THROUGHPUT, MEMBERS, RANGE, SPEED_COST, THROUGHPUT_COST, ARRAY_COST;
    static final ModConfigSpec.BooleanValue POWER_ENABLED;
    static final ModConfigSpec.IntValue CAPACITY_FE, IDLE_FE, OPERATION_FE, UPGRADE_SURCHARGE_FE;
    record Published(long revision, FactoryBalance balance) {}
    private static volatile Published published = new Published(0, FactoryBalance.DEFAULT);
    static {
        var builder = new ModConfigSpec.Builder();
        var base = FactoryBalance.DEFAULT;
        SPEED = tiers(builder, "speedTicks", "Ticks between dispatch rounds, from level zero.", base.intervals(),
                FactoryBalance.MIN_SPEED_TICKS, FactoryBalance.MAX_SPEED_TICKS);
        THROUGHPUT = tiers(builder, "throughputMultiplier", "Per-round budget multiplier for all four media.",
                base.multipliers(), 1, FactoryBalance.MAX_THROUGHPUT_MULTIPLIER);
        MEMBERS = tiers(builder, "arrayMembers", "Maximum array members including the primary machine.", base.members(), 1, 64);
        RANGE = tiers(builder, "rangeRadius", "Cube radius for no card, T1 and T2, respectively.", base.radii(), 1, 64);
        SPEED_COST = costs(builder, "speedCost", base.speedCosts());
        THROUGHPUT_COST = costs(builder, "throughputCost", base.throughputCosts());
        ARRAY_COST = costs(builder, "arrayCost", base.arrayCosts());
        builder.push("power");
        POWER_ENABLED = builder.comment("Require FE to operate factory controllers.").define("enabled", base.powerEnabled());
        CAPACITY_FE = builder.defineInRange("capacityFe", base.capacityFe(), 1, FactoryBalance.MAX_FE);
        IDLE_FE = builder.comment("Idle FE per scheduled tick of a loaded controller with running lines.").defineInRange("idleFe", base.idleFe(), 0, FactoryBalance.MAX_FE);
        OPERATION_FE = builder.comment("Base cost of starting an admitted transfer operation.")
                .defineInRange("operationFe", base.operationFe(), 0, FactoryBalance.MAX_FE);
        UPGRADE_SURCHARGE_FE = builder.comment("Additional FE per installed upgrade level per operation.")
                .defineInRange("upgradeSurchargeFe", base.upgradeSurchargeFe(), 0, FactoryBalance.MAX_FE);
        builder.pop();
        SPEC = builder.build();
    }

    private FactoryServerConfig() {}

    private static List<ModConfigSpec.IntValue> costs(ModConfigSpec.Builder builder, String key, List<Integer> amounts) {
        return tiers(builder, key, "Chips consumed to advance from the indicated current level.", amounts, 1, FactoryBalance.MAX_COST);
    }

    private static List<ModConfigSpec.IntValue> tiers(ModConfigSpec.Builder builder, String key, String description,
                                                      List<Integer> amounts, int min, int max) {
        builder.comment(description).push(key);
        var result = IntStream.range(0, amounts.size()).mapToObj(i ->
                builder.defineInRange("level" + i, amounts.get(i).intValue(), min, max)).toList();
        builder.pop();
        return result;
    }

    public static void register(ModContainer container, IEventBus bus) {
        container.registerConfig(ModConfig.Type.SERVER, SPEC, "autoui-server.toml");
        bus.addListener(FactoryServerConfig::load);
        bus.addListener(FactoryServerConfig::reload);
        bus.addListener(FactoryServerConfig::unload);
    }

    private static void load(ModConfigEvent.Loading event) { if (event.getConfig().getSpec() == SPEC) refresh(); }
    private static void reload(ModConfigEvent.Reloading event) { if (event.getConfig().getSpec() == SPEC) refresh(); }
    private static void unload(ModConfigEvent.Unloading event) { if (event.getConfig().getSpec() == SPEC) publish(FactoryBalance.DEFAULT); }
    static FactoryBalance current() { return published.balance(); }
    static Published published() { return published; }
    private static synchronized void publish(FactoryBalance next) {
        if (!next.equals(published.balance())) published = new Published(Math.incrementExact(published.revision()), next);
    }
    private static List<Integer> values(List<ModConfigSpec.IntValue> source) {
        return source.stream().map(ModConfigSpec.IntValue::getAsInt).toList();
    }

    static void refresh() {
        var next = new FactoryBalance(values(SPEED), values(THROUGHPUT), values(MEMBERS), values(RANGE),
                values(SPEED_COST), values(THROUGHPUT_COST), values(ARRAY_COST), POWER_ENABLED.getAsBoolean(),
                CAPACITY_FE.getAsInt(), IDLE_FE.getAsInt(), OPERATION_FE.getAsInt(), UPGRADE_SURCHARGE_FE.getAsInt());
        publish(next);
    }
}
