package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Need;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.logistics.BlueprintDeviceScan.Epoch;
import dev.autoui.logistics.BlueprintDeviceScan.FaceProbe;
import dev.autoui.logistics.BlueprintDeviceScan.Identity;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.dag.DagGraph.Edge;
import dev.autoui.logistics.dag.EdgeRole;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Checks selected placements and special bindings without retaining capability handles between slices. */
final class BlueprintBindingScan {
    enum Result { PENDING, INVALID, COMPLETE }

    private final List<Slot> slots;
    private final List<Edge> feedback;
    private final DagLineState dag;
    private final Map<BlockPos, Identity> identities;
    private final Map<BlockPos, Epoch> epochs = new HashMap<>();
    private final boolean confirm;
    private int slotIndex, face, special, edgeIndex, accessIndex;
    private boolean authorized;
    private FaceProbe probe;
    private BlueprintFeedbackScan edgeCheck;

    BlueprintBindingScan(List<Slot> slots, DagLineState dag, Map<BlockPos, Identity> identities, boolean confirm) {
        this.slots = slots;
        this.feedback = dag == null ? List.of()
                : dag.graph.edges().stream().filter(edge -> edge.role() == EdgeRole.FEEDBACK).toList();
        this.dag = dag;
        this.identities = identities;
        this.confirm = confirm;
    }

    Map<BlockPos, Epoch> epochs() { return epochs; }

    Result advance(ServerPlayer player, ProbeScope scope, BlueprintScanBudget budget) {
        while (slotIndex < slots.size()) {
            var placement = slots.get(slotIndex).placement();
            if (placement == null) {
                if (!budget.maintain()) return Result.PENDING;
                slotIndex++;
                continue;
            }
            var pos = placement.pos();
            var identity = identities.get(pos);
            if (!authorized) {
                if (!budget.maintain() || !budget.probe(BlueprintDeviceScan.accessCalls(identity.partner()))) return Result.PENDING;
                var epoch = confirm ? new Epoch(scope.level(), pos, identity.partner()) : identity.discovery();
                if (!epoch.current || !BlueprintDeviceScan.sameInstance(scope.level(), pos, placement.block(), identity)
                        || !BlueprintDeviceScan.accessible(scope, player, pos, identity.partner()) || !epoch.current) return Result.INVALID;
                epochs.put(pos, epoch);
                authorized = true;
            }
            if (confirm) {
                while (face < placement.ports().size()) {
                    var need = placement.ports().get(face);
                    if (probe == null) probe = new FaceProbe(need, false);
                    if (!probe.advance(player, scope, pos, placement.block(), identity, epochs.get(pos), budget)) return Result.PENDING;
                    if (probe.available == null || !probe.available.supports(need)) return Result.INVALID;
                    probe = null;
                    face++;
                }
            }
            slotIndex++;
            face = 0;
            authorized = false;
        }
        if (dag == null) return Result.COMPLETE;
        while (special < slots.size()) {
            var slot = slots.get(special);
            if (slot.memberId() != 0 || !dag.graph.policy(slot.id()).handoff()) {
                if (!budget.maintain()) return Result.PENDING;
                special++;
                continue;
            }
            var placement = slot.placement();
            var pos = placement.pos();
            boolean storage = false;
            while (face < placement.ports().size()) {
                var port = placement.ports().get(face);
                if (probe == null) probe = new FaceProbe(new Need(port.type(), port.side(), false, false), true);
                if (!probe.advance(player, scope, pos, placement.block(), identities.get(pos), epochs.get(pos), budget)) {
                    return Result.PENDING;
                }
                storage = probe.available != null && probe.storage;
                probe = null;
                face++;
                if (storage) break;
            }
            if (!storage) return Result.INVALID;
            special++;
            face = 0;
        }
        while (edgeIndex < feedback.size()) {
            if (edgeCheck == null) edgeCheck = new BlueprintFeedbackScan(dag, feedback.get(edgeIndex));
            var result = edgeCheck.advance(player, scope, identities, epochs, budget);
            if (result != Result.COMPLETE) return result;
            edgeCheck = null;
            edgeIndex++;
        }
        // A provider can revoke access to an earlier slot. Finish the live authorization pass
        // after all provider calls, then leave only the callback-free identity check at publication.
        while (accessIndex < slots.size()) {
            var placement = slots.get(accessIndex).placement();
            var pos = placement.pos();
            var identity = identities.get(pos);
            var epoch = epochs.get(pos);
            if (!epoch.current || !BlueprintDeviceScan.sameInstance(scope.level(), pos, placement.block(), identity)) {
                return Result.INVALID;
            }
            if (!budget.maintain() || !budget.probe(BlueprintDeviceScan.accessCalls(identity.partner()))) return Result.PENDING;
            if (!BlueprintDeviceScan.accessible(scope, player, pos, identity.partner()) || !epoch.current) return Result.INVALID;
            accessIndex++;
        }
        return Result.COMPLETE;
    }
}
