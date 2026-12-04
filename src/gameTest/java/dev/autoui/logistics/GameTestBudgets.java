package dev.autoui.logistics;

import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.MediaType;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;

import java.util.Map;

/** Limits only the requested media budgets for one synchronous GameTest. */
final class GameTestBudgets implements AutoCloseable {
    private final ServerLevel level;
    private final LiveLineData original;

    private GameTestBudgets(GameTestHelper helper, Map<MediaType, Integer> limits) {
        var defaults = ExecutionProfile.DEFAULT;
        var profile = new ExecutionProfile(defaults.maxNodes(), defaults.maxEdges(), defaults.maxDepth(),
                defaults.allowedMedia(), defaults.allowFeedbackEdges(), defaults.allowCrossCanvasHandoff(),
                defaults.maxEdgeAttempts(),
                limits.getOrDefault(MediaType.ITEM, defaults.maxItems()),
                limits.getOrDefault(MediaType.FLUID, defaults.maxFluid()),
                limits.getOrDefault(MediaType.ENERGY, defaults.maxEnergy()),
                defaults.intervalTicks(), defaults.controllerRadius(), defaults.directRadius(),
                defaults.maxParallelMembersPerNode(), defaults.maxHandoffPeersPerBuffer(),
                limits.getOrDefault(MediaType.CHEMICAL, defaults.chemicalBudgetPerTurn()), defaults.maxBackoffMultiplier());
        level = helper.getLevel();
        original = LiveLineData.get(level);
        level.getDataStorage().set(LiveLineData.FILE_ID, new LiveLineData(profile));
    }

    static GameTestBudgets limit(GameTestHelper helper, MediaType medium, int units) {
        return limit(helper, Map.of(medium, units));
    }

    static GameTestBudgets limit(GameTestHelper helper, Map<MediaType, Integer> limits) {
        return new GameTestBudgets(helper, limits);
    }

    @Override public void close() {
        level.getDataStorage().set(LiveLineData.FILE_ID, original);
        LiveLineData.get(level);
    }
}
