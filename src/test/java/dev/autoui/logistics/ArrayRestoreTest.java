package dev.autoui.logistics;

import dev.autoui.logistics.dag.CompileBudget;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.dag.NodePolicy;
import dev.autoui.logistics.dag.ParallelDispatchMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ArrayRestoreTest {
    private static DagLineState group(int total) {
        var members = IntStream.range(1, total).boxed().toList();
        var policy = new NodePolicy(false, ParallelDispatchMode.ROUND_ROBIN, members);
        var graph = new DagGraph(List.of(0), List.of(), List.of(), Map.of(0, policy), ExecutionProfile.DEFAULT);
        var block = ResourceLocation.withDefaultNamespace("barrel");
        var extras = new HashMap<Integer, DagLineState.Device>();
        for (int id : members) extras.put(id, new DagLineState.Device(BlockPos.ZERO.east(id), block, Direction.UP, Direction.DOWN));
        return new DagLineState(graph, Map.of(0, new DagLineState.Device(BlockPos.ZERO, block, Direction.UP, Direction.DOWN)),
                Map.of(0, extras));
    }

    @Test
    void narrowedHostPreservesItsExistingMembersButCannotReattachARemovedMemberThroughUndo() {
        LiveLineDataTest.bootstrap();
        var wide = group(17);
        var old = new CanvasGraphEdits.Configuration(wide);
        assertEquals(wide.members, CanvasGraphEdits.restore(null, wide, ExecutionProfile.DEFAULT, old, CompileBudget.candidate()).members);
        var now = group(16);
        var rejected = assertThrows(DagGraphEditing.Refused.class,
                () -> CanvasGraphEdits.restore(null, now, ExecutionProfile.DEFAULT, old, CompileBudget.candidate()));
        assertEquals("limit", rejected.getMessage());
        assertEquals(16, now.memberIds(0).length);
    }
}
