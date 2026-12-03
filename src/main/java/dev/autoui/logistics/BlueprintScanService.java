package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Placement;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Port;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Slot;
import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.BlueprintDeviceScan.Identity;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.media.BlueprintMediaBindings;
import dev.autoui.logistics.media.MediaLinkSpec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/** Owns one short-lived, single-use preview per server connection. All operations run on the server thread. */
@EventBusSubscriber(modid = AutoUi.ID)
public final class BlueprintScanService {
    private static final int SCAN_INTERVAL = 40, CONFIRM_INTERVAL = 4, PREVIEW_TTL = 20 * 120;
    private static final Map<ServerPlayer, Session> SESSIONS = new WeakHashMap<>();

    private BlueprintScanService() {}

    private static final class Session {
        Integer lastScan, lastConfirm;
        Preview preview;
    }

    private record Install(DagLineState dag, BlueprintMediaBindings.Prepared media) {}

    private record Preview(UUID token, int tick, ResourceKey<Level> dimension, BlockPos anchor,
                           WeakReference<FactoryController.Entity> controller, WeakReference<Line> line,
                           DagLineState oldDag, List<MediaLinkSpec> oldMedia, Install install,
                           List<Slot> slots, Map<BlockPos, Identity> identities) {
        boolean matches(Line current) {
            return current.dag == oldDag && oldMedia.equals(BlueprintMediaBindings.configuration(current.media));
        }
    }

    static Reply scan(ServerPlayer player, ScanRequest request) {
        var id = request.requestId();
        int now = player.serverLevel().getServer().getTickCount();
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        if (session.lastScan != null && now - session.lastScan < SCAN_INTERVAL) return status(id, Status.THROTTLED);
        session.lastScan = now;
        session.preview = null;
        if (!request.valid()) return status(id, Status.INVALID_REQUIREMENTS);
        if (!ControllerAccess.canAct(player)) return status(id, Status.UNAUTHORIZED);
        var decoded = WorkflowBlueprint.decode(request.blueprintJson());
        if (!decoded.isSuccess()) {
            return status(id, decoded.errors().getFirst().code() == WorkflowBlueprint.ErrorCode.LEGACY_VERSION
                    ? Status.LEGACY_VERSION : Status.INVALID_REQUIREMENTS);
        }
        var level = player.serverLevel();
        var owned = LiveLineData.get(level).findLines(player.getUUID());
        var anchor = owned == null ? null : owned.controllerPos;
        if (!BlueprintDeviceScan.loaded(level, anchor) || !ControllerAccess.available(level, player, anchor)) {
            return status(id, Status.CONTROLLER_REQUIRED);
        }
        if (!current(owned, request.expectedLine())) return status(id, Status.STALE_LINE);
        var line = owned.active();
        if (line.hasPendingItems()) return status(id, Status.PENDING_ITEMS);
        var blueprint = decoded.blueprint();
        var requirements = BlueprintWorldMatcher.requirementsFrom(blueprint);
        var candidates = BlueprintDeviceScan.collect(player, anchor, requirements);
        var plan = BlueprintWorldMatcher.match(requirements, candidates.candidates());
        boolean truncated = candidates.truncated() || plan.truncated();
        if (!plan.isComplete()) return new Reply(id, Status.INCOMPLETE, null, truncated, plan.slots());

        Install install;
        try {
            install = prepare(blueprint, plan.slots(), candidates.identities());
        } catch (IllegalArgumentException error) {
            return new Reply(id, Status.INVALID_REQUIREMENTS, null, truncated, plan.slots());
        }
        var token = UUID.randomUUID();
        var identities = new HashMap<BlockPos, Identity>();
        for (var slot : plan.slots()) {
            var pos = slot.placement().pos();
            identities.put(pos, candidates.identities().get(pos));
        }
        session.preview = new Preview(token, now, level.dimension(), anchor,
                new WeakReference<>(FactoryController.loaded(level, anchor)), new WeakReference<>(line),
                line.dag, BlueprintMediaBindings.configuration(line.media), install, plan.slots(), Map.copyOf(identities));
        return new Reply(id, Status.READY, token, truncated, plan.slots());
    }

    static Reply confirm(ServerPlayer player, ConfirmRequest request) {
        var id = request.requestId();
        int now = player.serverLevel().getServer().getTickCount();
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        if (session.lastConfirm != null && now - session.lastConfirm < CONFIRM_INTERVAL) return status(id, Status.THROTTLED);
        session.lastConfirm = now;
        if (!request.valid()) return status(id, Status.INVALID_REQUIREMENTS);
        var preview = session.preview;
        if (preview == null || !preview.token().equals(request.token())) return status(id, Status.STALE_PREVIEW);
        session.preview = null;
        if (expired(preview.tick(), now)) return status(id, Status.STALE_PREVIEW);
        if (!ControllerAccess.canAct(player)) return status(id, Status.UNAUTHORIZED);
        var level = player.serverLevel();
        if (!level.dimension().equals(preview.dimension())) return status(id, Status.STALE_PREVIEW);
        var data = LiveLineData.get(level);
        var owned = data.findLines(player.getUUID());
        var anchor = owned == null ? null : owned.controllerPos;
        if (!BlueprintDeviceScan.loaded(level, anchor) || !ControllerAccess.available(level, player, anchor)) {
            return status(id, Status.CONTROLLER_REQUIRED);
        }
        if (!current(owned, request.expectedLine()) || owned.active() != preview.line().get()) return status(id, Status.STALE_LINE);
        if (!preview.anchor().equals(anchor) || FactoryController.loaded(level, anchor) != preview.controller().get()) {
            return status(id, Status.STALE_PREVIEW);
        }
        var line = owned.active();
        if (!preview.matches(line)) return status(id, Status.STALE_PREVIEW);
        if (line.hasPendingItems()) return status(id, Status.PENDING_ITEMS);
        var scope = ControllerAccess.world(level, player.getUUID(), anchor);
        for (var slot : preview.slots()) {
            if (!BlueprintDeviceScan.stillMatches(player, scope, slot, preview.identities().get(slot.placement().pos()))) {
                return status(id, Status.DEVICE_CHANGED);
            }
        }
        if (!preview.matches(line)) return status(id, Status.STALE_PREVIEW);
        if (line.hasPendingItems()) return status(id, Status.PENDING_ITEMS);

        // Both replacements are already built and validated; no world lookup or fallible binding follows.
        LiveLineService.replaceGraph(data, line, preview.install().dag());
        preview.install().media().applyTo(line.media);
        return status(id, Status.APPLIED);
    }

    private static Install prepare(WorkflowBlueprint blueprint, List<Slot> slots, Map<BlockPos, Identity> identities) {
        var placements = new HashMap<Integer, Placement>();
        for (var slot : slots) placements.put(slot.id(), slot.placement());
        var devices = new HashMap<Integer, DagLineState.Device>();
        for (var node : blueprint.nodes()) {
            var placement = placements.get(node.id());
            boolean furnace = identities.get(placement.pos()).entity().get() instanceof AbstractFurnaceBlockEntity;
            var defaultIn = node.input() != null ? node.input() : furnace ? Direction.UP : Direction.NORTH;
            var defaultOut = node.output() != null ? node.output() : furnace ? Direction.DOWN : Direction.NORTH;
            var in = placement.faces().getOrDefault(Port.ITEM_INPUT, defaultIn);
            var out = placement.faces().getOrDefault(Port.ITEM_OUTPUT, defaultOut);
            devices.put(node.id(), new DagLineState.Device(placement.pos(), placement.block(), in, out));
        }
        return new Install(new DagLineState(blueprint.graph(), devices), BlueprintMediaBindings.prepare(blueprint.media(), placements));
    }

    static boolean expired(int created, int now) { return now - created >= PREVIEW_TTL; }

    private static boolean current(PlayerLines owned, String id) { return owned != null && owned.active().id.equals(id); }

    private static Reply status(UUID request, Status status) { return new Reply(request, status, null, false, List.of()); }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) SESSIONS.remove(player);
    }

    @SubscribeEvent
    public static void cloned(PlayerEvent.Clone event) {
        if (event.getOriginal() instanceof ServerPlayer player) SESSIONS.remove(player);
    }

    @SubscribeEvent
    public static void dimensionChanged(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            var session = SESSIONS.get(player);
            if (session != null) session.preview = null;
        }
    }
}
