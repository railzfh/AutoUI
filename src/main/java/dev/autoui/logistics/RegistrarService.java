package dev.autoui.logistics;

import dev.autoui.AutoUi;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.Line;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarClick;
import dev.autoui.logistics.registry.RegistrarConfig;
import dev.autoui.logistics.registry.RegistrarConfig.Filter;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Op;
import dev.autoui.logistics.registry.RegistrarNetwork.Request;
import dev.autoui.logistics.registry.RegistrarRegistry;
import dev.autoui.logistics.registry.RegistrarRegistry.Device;
import dev.autoui.logistics.registry.RegistrarRegistry.Library;
import dev.autoui.logistics.registry.RegistrarRegistry.Ref;
import dev.autoui.logistics.registry.RegistrarScope;
import dev.autoui.logistics.registry.RegistrarSnapshot;
import dev.autoui.logistics.registry.RegistrarPorts;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static dev.autoui.logistics.registry.RegistrarRegistry.GLOBAL;

/** Server-thread registrar commands. Every physical or graph write is authorized anew. */
public final class RegistrarService {
    private static final ResourceLocation WAND = ResourceLocation.fromNamespaceAndPath(AutoUi.ID, "device_registrar");

    private RegistrarService() {}

    record Context(LiveLineData data, PlayerLines owner, ProbeScope access) {
        Library library() { return owner.registrar; }
        RegistrarConfig config() { return library().config(); }
        String selected() { return config().scope(owner.active().id); }

        boolean knowsScope(String id) { return GLOBAL.equals(id) || owner.byId(id) != null; }

        void dirty() {
            library().touch();
            data.setDirty();
        }
    }

    public static void open(ServerPlayer player) {
        if (!held(player)) return;
        var ctx = context(player, true);
        if (ctx == null) {
            feedback(player, "denied");
            RegistrarSessions.send(player, null, false);
            return;
        }
        if (ctx.config().deleting()) {
            ctx.config().opened();
            ctx.dirty();
        }
        RegistrarSessions.send(player, ctx, true);
    }

    public static void click(ServerPlayer player, BlockPos pos, Direction side, boolean sneak) {
        if (!held(player)) return;
        if (pos == null || !player.canInteractWithBlock(pos, 1.0)) {
            feedback(player, "unavailable");
            return;
        }
        var ctx = context(player, true);
        if (ctx == null) {
            feedback(player, "denied");
            return;
        }
        var before = ctx.owner().active().graphRevision;
        try {
            feedback(player, click(ctx, pos, side, sneak));
        } catch (RegistrarGraphEdits.Rejected rejected) {
            feedback(player, rejected.getMessage());
        } catch (IllegalArgumentException rejected) {
            feedback(player, diagnostic(rejected));
        }
        RegistrarSessions.send(player, ctx, false);
        if (!before.equals(ctx.owner().active().graphRevision)) LiveLineService.syncGraph(player);
    }

    private static String click(Context ctx, BlockPos pos, Direction face, boolean sneak) {
        requireAvailable(ctx.access(), pos);
        var level = ctx.access().level();
        var block = block(level, pos);
        require(block != null, "unavailable");
        var at = ctx.data().registrar.at(pos);
        require(at == null || at.library() == ctx.library(), "occupied");
        var found = at == null ? null : at.device();
        var config = ctx.config().state();
        var target = ctx.selected();
        var kind = RegistrarClick.choose(ctx.config().deleting(), config.rebind() != null, found != null, sneak);
        var batch = new RegistrarGraphEdits.Batch(ctx.owner());
        if (kind == RegistrarClick.Kind.DELETE_HINT) return "delete_hint";
        if (kind == RegistrarClick.Kind.UNREGISTER) {
            require(found != null, "unavailable");
            batch.unregister(found);
            batch.commit();
            ctx.library().remove(found.id());
            ctx.dirty();
            return "unregistered";
        }

        var scope = ctx.library().scope(target);
        var tags = config.tags().stream().filter(scope.tags()::contains).toList();
        var line = ctx.owner().byId(target);
        if (kind == RegistrarClick.Kind.REBIND) {
            var lost = ctx.library().device(config.rebind());
            require(lost != null && lost.lost() && visible(ctx, target, lost), "stale");
            validateClick(kind, face, block, lost.block());
            require(found == null || found.id().equals(lost.id()), "occupied");
            requireFree(ctx, pos);
            var replacement = lost.withBinding(pos, face, false);
            batch.update(lost, replacement);
            batch.validatePlacement(ctx.access(), lost.id());
            batch.commit();
            ctx.config().rebind(null);
            ctx.dirty();
            return "rebound";
        }
        if (found != null) {
            require(!found.lost() && found.block().equals(block), "unavailable");
        }
        requireFree(ctx, pos);

        int array = sneak ? config.array() : -1;
        var destination = array == -1 ? null : scope.array(array);
        require(array == -1 || destination != null && line != null, "stale");
        validateClick(kind, face, block, destination == null ? null : destination.block());
        Device next;
        if (found == null) {
            next = new Device(UUID.randomUUID(), target, pos, face, block, false, Map.of());
        } else if (destination != null || found.scope().equals(target)) {
            require(destination == null || RegistrarGraphEdits.usableIn(found, line), "denied");
            next = sneak ? found.withBinding(pos, face, false) : found;
        } else {
            // GLOBAL keeps a draft per canvas. A local-to-local move carries the device's draft.
            next = GLOBAL.equals(target)
                    ? new Device(found.id(), target, pos, sneak ? face : found.front(), block, false, found.tags(), found.drafts())
                    : new Device(found.id(), target, pos, sneak ? face : found.front(), block, false, Map.of())
                            .withPorts(target, found.ports(found.shared() ? target : found.scope()));
        }
        next = next.withTags(target, tags);
        if (found == null) batch.put(next);
        else batch.update(found, next);
        if (destination != null) batch.attach(line, array, next, true);
        if (destination != null || found != null && found.front() != next.front()) batch.validatePlacement(ctx.access(), next.id());
        if (batch.commit()) ctx.dirty();
        if (destination != null) return "array_joined";
        if (found == null) return "registered";
        return sneak ? "front_updated" : "tags_updated";
    }

    static String apply(ServerPlayer player, String op, String scope, String value, int number) {
        try {
            var request = new Request(Op.valueOf(op), scope, value, number, RegistrarNetwork.NO_VIEW);
            return apply(player, context(player, false), request);
        } catch (IllegalArgumentException invalid) {
            return diagnostic(invalid);
        }
    }

    static String apply(ServerPlayer player, Context ctx, Request request) {
        if (ctx == null) return "denied";
        var op = request.op();
        if (op == Op.SYNC) return null;
        var selected = ctx.selected();
        var target = request.scope().isEmpty() ? selected : request.scope();
        if (op == Op.SELECT_SCOPE && !request.value().isEmpty()) target = request.value();
        if (!ctx.knowsScope(target)) return "stale";
        boolean canvas = op.canvasEdit() || (op == Op.COLOR || op == Op.ARRAY_CREATE) && target.equals(ctx.owner().active().id);
        if (!canvas && !held(player)) return "denied";
        if (canvas && !target.equals(ctx.owner().active().id)) return "stale";
        try {
            if (op.canvasEdit()) {
                graphEdit(ctx, request);
                return null;
            }
            configure(ctx, request, target);
            return null;
        } catch (IllegalArgumentException rejected) {
            return diagnostic(rejected);
        }
    }

    private static void configure(Context ctx, Request request, String target) {
        var config = ctx.config();
        var scope = ctx.library().scope(target);
        var value = request.value();
        int number = request.number();
        var selected = ctx.selected();
        switch (request.op()) {
            case SELECT_SCOPE -> config.select(target);
            case TAG_CREATE -> {
                var name = name(value);
                require(scope.tags().contains(name) || scope.tags().size() < RegistrarRegistry.MAX_TAGS, "limit");
                scope.createTag(name);
            }
            case TAG_DELETE -> {
                require(scope.tags().contains(value), "stale");
                ctx.library().deleteTag(target, value);
            }
            case TAG_TOGGLE -> {
                require(selected.equals(target) && scope.tags().contains(value), "stale");
                config.select(target);
                config.toggleTag(value);
            }
            case ARRAY_SELECT -> {
                require(selected.equals(target) && (number == -1 || scope.array(number) != null), "stale");
                config.select(target);
                config.array(number);
            }
            case REBIND_SELECT -> {
                require(selected.equals(target), "stale");
                UUID id = null;
                if (!value.isEmpty()) {
                    var device = device(ctx, value);
                    require(device.lost() && visible(ctx, target, device), "stale");
                    id = device.id();
                }
                config.select(target);
                config.rebind(id);
            }
            case HIGHLIGHT -> {
                require(selected.equals(target), "stale");
                config.highlight(flag(number));
            }
            case FILTER -> {
                require(selected.equals(target), "stale");
                filter(config, scope, target, value, number);
            }
            case CLEAR -> {
                require(selected.equals(target), "stale");
                config.clear();
            }
            case DELETE_MODE -> {
                require(selected.equals(target), "stale");
                config.deleting(flag(number));
            }
            case COLOR -> scope.color(number);
            case ARRAY_CREATE -> {
                require(!GLOBAL.equals(target), "invalid");
                require(scope.arrays().size() < RegistrarRegistry.MAX_ARRAYS, "limit");
                scope.createArray(name(value));
            }
            default -> throw new RegistrarGraphEdits.Rejected("invalid");
        }
        ctx.dirty();
    }

    private static void filter(RegistrarConfig config, RegistrarScope scope, String target, String value, int number) {
        var args = value.split(":", 2);
        var mode = Filter.valueOf(args[0]);
        String argument = args.length == 2 ? args[1] : "";
        switch (mode) {
            case ARRAY -> {
                int id = argument.isEmpty() ? (number < 0 ? config.state().array() : number) : Integer.parseInt(argument);
                require(scope.array(id) != null, "stale");
                argument = Integer.toString(id);
            }
            case TAG -> {
                if (argument.isEmpty()) argument = config.state().tags().stream().findFirst().orElse("");
                require(scope.tags().contains(argument), "stale");
            }
            default -> require(argument.isEmpty(), "invalid");
        }
        if (mode == Filter.ARRAY || mode == Filter.TAG) config.select(target);
        config.filter(mode, argument);
    }

    private static void graphEdit(Context ctx, Request request) {
        var line = ctx.owner().active();
        var batch = new RegistrarGraphEdits.Batch(ctx.owner());
        Device removed = null;
        switch (request.op()) {
            case REFERENCE -> {
                var device = device(ctx, request.value());
                require(RegistrarGraphEdits.usableIn(device, line), "denied");
                requireActive(ctx.access(), device);
                requireFree(ctx, device.pos());
                batch.attach(line, request.number(), device, false);
                if (request.number() != -1) batch.validatePlacement(ctx.access(), device.id());
            }
            case REMOVE -> {
                removed = device(ctx, request.value());
                require(RegistrarGraphEdits.usableIn(removed, line), "denied");
                if (!removed.lost()) requireAvailable(ctx.access(), removed.pos());
                batch.detach(line, removed);
            }
            case PORT -> {
                var device = device(ctx, request.value());
                require(RegistrarGraphEdits.usableIn(device, line), "denied");
                requireActive(ctx.access(), device);
                requireFree(ctx, device.pos());
                int index = request.number() / RegistrarPorts.MODE_COUNT, mode = request.number() % RegistrarPorts.MODE_COUNT;
                var media = RegistrarPorts.media(index);
                require(line.profile.allowedMedia().contains(media), "limit");
                require(mode == 0 || !StockRelay.BLOCK.getId().equals(device.block())
                        && RegistrarPorts.canDeclare(device.block(), media, RegistrarPorts.face(index)), "unavailable");
                var slot = RegistrarGraphEdits.find(line.dag, device.id());
                if (slot != null) {
                    for (int member : line.dag.memberIds(slot.node())) {
                        var binding = line.dag.device(slot.node(), member);
                        if (binding.lost() || device.id().equals(binding.deviceId())) continue;
                        var other = ctx.library().device(binding.deviceId());
                        require(RegistrarGraphEdits.matches(other, binding) && RegistrarGraphEdits.usableIn(other, line), "stale");
                        requireActive(ctx.access(), other);
                        requireFree(ctx, other.pos());
                    }
                }
                batch.port(line, device, index, mode);
            }
            default -> throw new RegistrarGraphEdits.Rejected("invalid");
        }
        if (batch.commit()) {
            if (removed != null && removed.lost()) RegistrarGraphEdits.dropUnreferencedLosses(ctx.owner());
            ctx.dirty();
        }
    }

    static CompoundTag snapshot(ServerPlayer player) { return snapshot(context(player, false)); }

    static CompoundTag snapshot(Context ctx) {
        if (ctx == null) return RegistrarSnapshot.empty();
        var names = new LinkedHashMap<String, String>();
        ctx.owner().all().forEach(line -> names.put(line.id, line.name));
        var refs = RegistrarGraphEdits.refs(ctx.owner());
        return RegistrarSnapshot.write(ctx.library(), names, ctx.owner().active().id, ctx.access().level().dimension().location(),
                device -> access(ctx.access(), device.pos()) == Availability.AVAILABLE,
                device -> refs.getOrDefault(device.id(), List.of()));
    }

    static void observeMissing(ServerLevel level, BlockPos pos) {
        var data = LiveLineData.get(level);
        RegistrarWorldEvents.observe(level, data, data.registrar.at(pos), null);
    }

    static boolean held(ServerPlayer player) {
        return WAND.equals(BuiltInRegistries.ITEM.getKey(player.getMainHandItem().getItem()))
                || WAND.equals(BuiltInRegistries.ITEM.getKey(player.getOffhandItem().getItem()));
    }

    static Context context(ServerPlayer player, boolean initialize) {
        if (!ControllerAccess.canAct(player)) return null;
        var data = LiveLineData.get(player.serverLevel());
        var owner = data.findLines(player.getUUID());
        var access = ControllerAccess.graph(player, owner == null ? null : owner.controllerPos);
        if (access == null) return null;
        if (owner == null && initialize) owner = data.editLines(player.getUUID());
        return owner == null ? null : new Context(data, owner, access);
    }

    static ResourceLocation block(ServerLevel level, BlockPos pos) {
        var state = level.getBlockState(pos);
        return state.isAir() ? null : BuiltInRegistries.BLOCK.getKey(state.getBlock());
    }

    private static boolean visible(Context ctx, String scope, Device device) {
        List<Ref> refs = device.shared() && !GLOBAL.equals(scope)
                ? RegistrarGraphEdits.refs(ctx.owner()).getOrDefault(device.id(), List.of()) : List.of();
        return RegistrarRegistry.visibleIn(device, scope, refs);
    }

    private static Device device(Context ctx, String value) {
        var id = UUID.fromString(value);
        require(value.equals(id.toString()), "invalid");
        var device = ctx.library().device(id);
        require(device != null, "stale");
        return device;
    }

    private static void requireActive(ProbeScope scope, Device device) {
        requireAvailable(scope, device.pos());
        require(!device.lost() && device.block().equals(block(scope.level(), device.pos())), "unavailable");
    }

    static Availability access(ProbeScope scope, BlockPos pos) {
        return UniversalDeviceAdapter.containerAccessQuietly(scope, pos);
    }

    private static void requireAvailable(ProbeScope scope, BlockPos pos) {
        var access = access(scope, pos);
        require(access == Availability.AVAILABLE, access == Availability.INACCESSIBLE ? "denied" : "unavailable");
    }

    private static void requireFree(Context ctx, BlockPos pos) {
        require(!ctx.data().nativeBound(pos, null), "occupied");
        var partner = UniversalDeviceAdapter.connectedChestPartner(ctx.access().level(), pos);
        require(partner == null || ctx.data().registrar.at(partner) == null && !ctx.data().nativeBound(partner, null), "occupied");
    }

    private static void validateClick(RegistrarClick.Kind kind, Direction face, ResourceLocation block, ResourceLocation expected) {
        var reason = RegistrarClick.rejection(kind, face, block, expected);
        require(reason == null, reason);
    }

    private static String name(String value) {
        var validity = LiveLineNetwork.LineSelection.validateDraft(value);
        require(validity == LiveLineNetwork.LineSelection.NameValidity.VALID, "invalid");
        return LiveLineNetwork.LineSelection.cleanName(value);
    }

    private static boolean flag(int value) {
        require(value == 0 || value == 1, "invalid");
        return value == 1;
    }

    static void require(boolean condition, String key) {
        if (!condition) throw new RegistrarGraphEdits.Rejected(key);
    }

    static void feedback(ServerPlayer player, String key) {
        if (key == null) return;
        var message = Component.translatable("autoui.registrar.feedback." + key);
        if ("type_mismatch".equals(key) || "horizontal_only".equals(key)) message.withStyle(ChatFormatting.RED);
        player.displayClientMessage(message, true);
    }

    private static String diagnostic(IllegalArgumentException error) {
        var reason = error.getMessage();
        if (reason == null) return "invalid";
        if (error instanceof RegistrarGraphEdits.Rejected) return reason;
        if (reason.equals("limit") || reason.contains("exceeds limit")) return "limit";
        if (reason.contains("held") || reason.contains("pending") || reason.contains("transit")) return "held";
        return "invalid";
    }

    // Called by the graph/blueprint owners before their own approved world write.
    static void validateGraphEdit(ProbeScope scope, DagLineState current, DagLineState next) {
        if (scope == null) throw new DagGraphEditing.Refused("denied");
        RegistrarBlueprint.validateEdit(LiveLineData.get(scope.level()), current, next);
    }

    record BlueprintBinding(UUID id, Direction front, boolean shared, RegistrarPorts draft) {}

    static BlueprintBinding blueprintCandidate(ProbeScope scope, String line, BlockPos pos, ResourceLocation block) {
        return RegistrarBlueprint.candidate(scope, line, pos, block);
    }

    static void applyBlueprint(ProbeScope scope, LiveLineData data, Line line, DagLineState candidate) {
        RegistrarBlueprint.apply(scope, data, line, candidate);
    }
}
