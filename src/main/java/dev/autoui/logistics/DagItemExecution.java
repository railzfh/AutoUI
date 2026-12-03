package dev.autoui.logistics;

import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.DagLineState.Transit;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.model.Status;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.function.Predicate;

final class DagItemExecution {
    private static final int EDGE_ATTEMPTS = 8, ITEMS_PER_CYCLE = 8;

    private DagItemExecution() {}

    static void run(ProbeScope scope, LiveLineData data, Line line) {
        var dag = line.dag;
        if (!line.running || dag.ordered.isEmpty()) return;
        dag.transit.values().forEach(transit -> transit.moved = 0);
        int count = dag.ordered.size(), windowSize = Math.min(count, EDGE_ATTEMPTS), visits = windowSize;
        int start = dag.nextEdge, remaining = ITEMS_PER_CYCLE;
        dag.nextEdge = (start + visits) % count;
        // Select a rotating bounded window, but always execute it in topological order.
        for (int i = 0; i < count && remaining > 0; i++) {
            if (Math.floorMod(i - start, count) >= windowSize) continue;
            int allowance = Math.max(1, remaining / visits--);
            var edge = dag.ordered.get(i);
            var transit = dag.edge(edge.id());
            try {
                remaining -= step(scope, data, dag, edge, transit, allowance);
            } catch (RuntimeException unusableCapability) {
                transit.state = "unavailable";
            }
            if (transit.moved > 0) {
                long tick = scope.level().getGameTime();
                if (dag.ordered.stream().anyMatch(next -> next.from() == edge.to())) line.telemetry.recordFeed(tick, transit.moved);
                else line.telemetry.recordOutput(tick, transit.moved);
            }
        }
    }

    private static int step(ProbeScope scope, LiveLineData data, DagLineState dag, DagGraph.Edge edge,
                            Transit transit, int budget) {
        if (!edge.enabled() || transit.fault != null) {
            transit.state = "paused";
            return 0;
        }
        if (edge.relay() != DagGraph.NO_RELAY) {
            String gate = DagDeviceAccess.relayState(scope, dag.devices.get(edge.relay()));
            if (!"ok".equals(gate)) {
                transit.state = gate;
                return 0;
            }
        }
        var from = DagDeviceAccess.port(scope, dag.devices.get(edge.from()), true, dag.devices);
        var to = DagDeviceAccess.port(scope, dag.devices.get(edge.to()), false, dag.devices);
        if (from.status() != Availability.AVAILABLE || to.status() != Availability.AVAILABLE) {
            transit.state = DagDeviceAccess.diagnostic(from.status() != Availability.AVAILABLE ? from.status() : to.status());
            return 0;
        }
        var source = from.handler();
        var target = to.handler();
        if (source == target) {
            transit.state = "unavailable";
            return 0;
        }
        return transfer(data, transit, source, target, stack -> routes(dag, edge, stack), stack -> to.accepts(scope, stack), budget);
    }

    static int transfer(LiveLineData data, Transit transit, IItemHandler source, IItemHandler target,
                        Predicate<ItemStack> routed, Predicate<ItemStack> accepted, int budget) {
        transit.moved = 0;
        budget = Math.min(budget, ITEMS_PER_CYCLE);
        if (budget <= 0) return 0;
        if (!transit.pending.isEmpty()) {
            int slots = target.getSlots();
            int start = transit.deliveryStart < slots ? transit.deliveryStart : 0;
            var outputs = TransferSlots.contiguous(slots, start);
            var delivered = deliver(data, transit, target, outputs, budget);
            int next = start + outputs.width();
            if (transit.pending.isEmpty()) transit.deliveryStart = 0;
            else transit.deliveryStart = delivered.moved() > 0 ? start : next == slots ? 0 : next;
            return delivered.moved() + delivered.unknown();
        }
        var cursor = transit.slots;
        cursor.prepare(source.getSlots(), target.getSlots());
        var inputs = cursor.sources();
        var outputs = cursor.targets();
        int offset = cursor.sourceOffset(), inspected = 0, spent = 0;
        int bestMove = 0, bestSource = -1, bestTarget = -1;
        int productive = cursor.productiveSource();
        boolean testedProductive = productive < 0;
        boolean retryTargets = false;
        var outcome = Status.EMPTY;
        try {
            for (int attempt = 0; attempt < inputs.size() && spent < budget; attempt++) {
                boolean fair = offset + attempt < inputs.width();
                if (fair) inspected++;
                int slot = inputs.sourceSlot(attempt, offset);
                testedProductive |= slot == productive;
                int remaining = budget - spent;
                var offer = source.extractItem(slot, remaining, true);
                if (offer == null || offer.isEmpty() || offer.getCount() > remaining || !routed.test(offer)) continue;
                if (!accepted.test(offer)) {
                    if (outcome == Status.EMPTY) outcome = Status.REJECTED;
                    continue;
                }
                var simulation = insert(target, outputs, offer, true);
                int room = simulation.moved();
                if (simulation.unknown() > 0 || room <= 0) {
                    retryTargets |= fair;
                    if (simulation.valid()) outcome = Status.BLOCKED;
                    else if (outcome == Status.EMPTY) outcome = Status.REJECTED;
                    continue;
                }
                var expected = offer.copy();
                ItemStack extracted;
                try {
                    extracted = source.extractItem(slot, room, false);
                } catch (RuntimeException unknownCommit) {
                    extracted = null;
                }
                if (extracted == null) {
                    spent += room;
                    fault(data, transit, "lost", room);
                    break;
                }
                if (extracted.isEmpty()) {
                    outcome = Status.BLOCKED;
                    continue;
                }
                transit.pending = extracted.copy();
                data.setDirty();
                if (!ItemStack.isSameItemSameComponents(expected, extracted) || extracted.getCount() > room) {
                    // The real extraction disagreed with simulation. Never deliver it under a different rule.
                    spent += room;
                    fault(data, transit, "rejected", 0);
                    break;
                }
                int amount = extracted.getCount();
                spent += amount;
                var delivered = deliver(data, transit, target, outputs, amount);
                if (delivered.moved() > bestMove || (slot == productive && delivered.moved() == remaining)) {
                    bestMove = delivered.moved();
                    bestSource = slot;
                    bestTarget = delivered.productiveSlot();
                }
                if (!transit.pending.isEmpty() || transit.fault != null) break;
            }
        } catch (RuntimeException unusableProbe) {
            // A later probe failing must not refund earlier extractions to sibling edges.
            outcome = Status.UNAVAILABLE;
        }
        // A fair slot spending the whole allowance is not evidence that the old fallback dried up.
        if (testedProductive && bestMove > 0) cursor.remember(bestSource, bestTarget);
        var observed = cursor.advance(inspected, retryTargets, spent > 0 ? Status.MOVED : outcome);
        if (outcome == Status.UNAVAILABLE) transit.state = "unavailable";
        else if (spent == 0) {
            transit.state = switch (observed) {
                case BLOCKED -> "blocked";
                case REJECTED -> "rejected";
                case SEARCHING -> "waiting";
                default -> "empty";
            };
        }
        return spent;
    }

    private static boolean routes(DagLineState dag, DagGraph.Edge edge, ItemStack stack) {
        String item = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        return dag.graph.route(edge.from(), item) == edge.id();
    }

    private static Delivery deliver(LiveLineData data, Transit transit, IItemHandler target, TransferSlots outputs, int budget) {
        var pending = transit.pending;
        int amount = Math.min(pending.getCount(), budget);
        var result = insert(target, outputs, pending.copyWithCount(amount), false);
        int accounted = result.moved() + result.unknown();
        transit.moved += result.moved();
        if (accounted > 0) {
            transit.pending = pending.copyWithCount(pending.getCount() - accounted);
            data.setDirty();
        }
        if (result.unknown() > 0) fault(data, transit, "lost", result.unknown());
        else transit.state = transit.pending.isEmpty() ? "running" : "held";
        return result;
    }

    private static void fault(LiveLineData data, Transit transit, String reason, int lost) {
        transit.fault = reason;
        transit.lost = lost;
        data.setDirty();
    }

    private record Delivery(int moved, int unknown, boolean valid, int productiveSlot) {}

    private static Delivery insert(IItemHandler target, TransferSlots outputs, ItemStack stack, boolean simulate) {
        int remaining = stack.getCount(), productiveSlot = -1, bestCount = 0;
        boolean valid = false;
        for (int attempt = 0; remaining > 0 && attempt < outputs.size(); attempt++) {
            int slot = outputs.targetSlot(attempt);
            try {
                if (!target.isItemValid(slot, stack)) continue;
            } catch (RuntimeException unavailableSlot) {
                break;
            }
            ItemStack rest;
            try {
                rest = target.insertItem(slot, stack.copyWithCount(remaining), simulate);
            } catch (RuntimeException unknownCommit) {
                rest = null;
            }
            if (rest == null || !rest.isEmpty() && (!ItemStack.isSameItemSameComponents(stack, rest)
                    || rest.getCount() > remaining)) {
                // A mutating call may already have accepted these items. They cannot be retried safely.
                return new Delivery(stack.getCount() - remaining, remaining, valid, productiveSlot);
            }
            // Some sided wrappers defer recipe validation to insertion even for an empty slot.
            int inserted = remaining - rest.getCount();
            valid |= !simulate || inserted > 0 || !target.getStackInSlot(slot).isEmpty() || target.getSlotLimit(slot) <= 0;
            if (!simulate && inserted > bestCount) {
                bestCount = inserted;
                productiveSlot = slot;
            }
            remaining = rest.getCount();
        }
        return new Delivery(stack.getCount() - remaining, 0, valid, productiveSlot);
    }
}
