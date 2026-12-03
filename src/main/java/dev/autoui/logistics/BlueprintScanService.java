package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.canvas.blueprint.BlueprintWorldMatcher.Role;
import dev.autoui.logistics.BlueprintDeviceScan.Identity;
import dev.autoui.logistics.BlueprintScanNetwork.ConfirmRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Placement;
import dev.autoui.logistics.BlueprintScanNetwork.Reply;
import dev.autoui.logistics.BlueprintScanNetwork.ScanRequest;
import dev.autoui.logistics.BlueprintScanNetwork.Slot;
import dev.autoui.logistics.BlueprintScanNetwork.Status;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.LiveLineNetwork.Devices;
import dev.autoui.logistics.LiveLineNetwork.Endpoint;
import dev.autoui.logistics.LiveLineNetwork.Route;
import dev.autoui.logistics.LiveLineNetwork.Telemetry;
import dev.autoui.logistics.media.BlueprintMediaBindings;
import dev.autoui.logistics.media.MediaLinkSpec;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;

import java.lang.ref.WeakReference;
import java.util.EnumSet;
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

    private record Preview(UUID token, int tick, ResourceKey<Level> dimension, BlockPos anchor,
                           WeakReference<FactoryController.Entity> controller, WeakReference<Line> line,
                           DagLineState dag, List<Slot> slots, Map<BlockPos, Identity> identities) {}

    static Reply scan(ServerPlayer player, ScanRequest request) {
        var id = request.requestId();
        int now = player.serverLevel().getServer().getTickCount();
        var session = SESSIONS.computeIfAbsent(player, ignored -> new Session());
        if (session.lastScan != null && now - session.lastScan < SCAN_INTERVAL) return status(id, Status.THROTTLED);
        session.lastScan = now;
        session.preview = null;
        if (!request.valid()) return status(id, Status.INVALID_REQUIREMENTS);
        if (!ControllerAccess.canAct(player)) return status(id, Status.UNAUTHORIZED);
        var level = player.serverLevel();
        var owned = LiveLineData.get(level).findLines(player.getUUID());
        var anchor = owned == null ? null : owned.controllerPos;
        if (!BlueprintDeviceScan.loaded(level, anchor) || !ControllerAccess.available(level, player, anchor)) {
            return status(id, Status.CONTROLLER_REQUIRED);
        }
        if (!current(owned, request.expectedLine())) return status(id, Status.STALE_LINE);
        var issue = BlueprintScanPlanner.requirementsIssue(request.slots());
        if (issue != null) return status(id, issue);

        var roles = EnumSet.noneOf(Role.class);
        for (var slot : request.slots()) roles.add(slot.role());
        var candidates = BlueprintDeviceScan.collect(player, anchor, roles);
        var slots = BlueprintScanPlanner.match(request.slots(), candidates.candidates());
        issue = BlueprintScanPlanner.layoutIssue(slots);
        var line = owned.active();
        if (issue == null && line.hasPendingItems()) issue = Status.PENDING_ITEMS;
        if (issue != null) return new Reply(id, issue, null, candidates.truncated(), slots);

        var token = UUID.randomUUID();
        var identities = new HashMap<BlockPos, Identity>();
        for (var slot : slots) {
            var pos = slot.placement().pos();
            identities.put(pos, candidates.identities().get(pos));
        }
        session.preview = new Preview(token, now, level.dimension(), anchor, new WeakReference<>(FactoryController.loaded(level, anchor)),
                new WeakReference<>(line), line.dag, slots, Map.copyOf(identities));
        return new Reply(id, Status.READY, token, candidates.truncated(), slots);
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
        if (line.dag != preview.dag()) return status(id, Status.STALE_PREVIEW);
        if (line.hasPendingItems()) return status(id, Status.PENDING_ITEMS);
        var scope = ControllerAccess.world(level, player.getUUID(), anchor);
        for (var slot : preview.slots()) {
            if (!BlueprintDeviceScan.stillMatches(player, scope, slot, preview.identities().get(slot.placement().pos()))) {
                return status(id, Status.DEVICE_CHANGED);
            }
        }

        install(line, preview.slots());
        if (BlueprintDeviceScan.loaded(level, line.relay)) LiveLineService.stopRelay(level, line, player.getUUID());
        else line.relay = null;
        data.setDirty();
        return status(id, Status.APPLIED);
    }

    private static void install(Line line, List<Slot> slots) {
        // Every binding is replaced, including old members and roles absent from the blueprint.
        line.stop();
        line.dag = null;
        line.source = line.target = null;
        line.additionalSources.clear();
        line.additionalTargets.clear();
        line.setMachine(null, null);
        MediaLinkSpec.Endpoint energySource = null, energyTarget = null, fluidSource = null, fluidTarget = null;
        for (var slot : slots) {
            var device = slot.placement();
            switch (slot.role()) {
                case SOURCE -> {
                    var endpoint = new Endpoint(device.pos(), device.side());
                    if (line.source == null) line.source = endpoint;
                    else line.additionalSources.add(endpoint);
                }
                case TARGET -> {
                    var endpoint = new Endpoint(device.pos(), device.side());
                    if (line.target == null) line.target = endpoint;
                    else line.additionalTargets.add(endpoint);
                }
                case MACHINE -> {
                    if (line.machine == null) {
                        line.setMachine(device.pos(), ResourceLocation.parse(device.blockId()));
                        line.machineInputSide = device.side();
                        line.machineOutputSide = device.outputSide();
                    } else line.additionalMachines.add(device.pos());
                }
                case ENERGY_SOURCE -> energySource = mediaEndpoint(device);
                case ENERGY_TARGET -> energyTarget = mediaEndpoint(device);
                case FLUID_SOURCE -> fluidSource = mediaEndpoint(device);
                case FLUID_TARGET -> fluidTarget = mediaEndpoint(device);
            }
        }
        BlueprintMediaBindings.replace(line.media, energySource, energyTarget, fluidSource, fluidTarget);
        line.route = line.machine == null ? Route.DIRECT : Route.FURNACE;
        line.sourceBlockId = line.targetBlockId = null;
        line.devices = Devices.UNKNOWN;
        line.deviceTelemetry = Telemetry.UNKNOWN;
        line.resetSourceObservations();
        line.resetTargetObservations();
        line.resetTransferHistory();
    }

    private static MediaLinkSpec.Endpoint mediaEndpoint(Placement placement) {
        var pos = placement.pos();
        return new MediaLinkSpec.Endpoint(pos.getX(), pos.getY(), pos.getZ(),
                MediaLinkSpec.Side.valueOf(placement.side().name()));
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
