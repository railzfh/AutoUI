package dev.autoui.logistics;

import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;

import java.util.Map;

/** Supplies an explicitly restricted profile for one synchronous GameTest. */
final class GameTestBudgets implements AutoCloseable {
    private final ServerLevel level;
    private final LiveLineData original;

    private GameTestBudgets(GameTestHelper helper, Map<MediaType, Integer> limits, int depth) {
        this(helper, limited(limits, depth));
    }

    private static ExecutionProfile limited(Map<MediaType, Integer> limits, int depth) {
        var defaults = ExecutionProfile.DEFAULT;
        return new ExecutionProfile(defaults.maxNodes(), defaults.maxEdges(), depth,
                defaults.allowedMedia(), defaults.allowFeedbackEdges(), defaults.allowCrossCanvasHandoff(),
                defaults.maxEdgeAttempts(),
                limits.getOrDefault(MediaType.ITEM, defaults.maxItems()),
                limits.getOrDefault(MediaType.FLUID, defaults.maxFluid()),
                limits.getOrDefault(MediaType.ENERGY, defaults.maxEnergy()),
                defaults.intervalTicks(), defaults.controllerRadius(), defaults.directRadius(),
                defaults.maxParallelMembersPerNode(), defaults.maxHandoffPeersPerBuffer(),
                limits.getOrDefault(MediaType.CHEMICAL, defaults.chemicalBudgetPerTurn()), defaults.maxBackoffMultiplier());
    }

    GameTestBudgets(GameTestHelper helper, ExecutionProfile profile) {
        level = helper.getLevel();
        original = LiveLineData.get(level);
        install(level, new LiveLineData(profile));
    }

    static GameTestBudgets limit(GameTestHelper helper, MediaType medium, int units) {
        return limit(helper, Map.of(medium, units));
    }

    static GameTestBudgets limit(GameTestHelper helper, Map<MediaType, Integer> limits) {
        return new GameTestBudgets(helper, limits, ExecutionProfile.DEFAULT.maxDepth());
    }

    static GameTestBudgets depth(GameTestHelper helper, int depth) {
        return new GameTestBudgets(helper, Map.of(), depth);
    }

    @Override public void close() {
        install(level, original);
    }

    /** Keep the loaded-host index in sync with a test replacement of the dimension store. */
    static void install(ServerLevel level, LiveLineData data) {
        level.getDataStorage().set(LiveLineData.FILE_ID, data);
        LiveLineData.get(level);
    }
}
