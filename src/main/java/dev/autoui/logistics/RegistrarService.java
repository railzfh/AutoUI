package dev.autoui.logistics;

import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.ControllerAccess.ActiveGraph;
import dev.autoui.logistics.ControllerAccess.HostRef;
import dev.autoui.logistics.ControllerAccess.ProbeScope;
import dev.autoui.logistics.LiveLineData.PlayerLines;
import dev.autoui.logistics.adapter.UniversalDeviceAdapter;
import dev.autoui.logistics.dag.DagGraph;
import dev.autoui.logistics.dag.DagGraphCodec;
import dev.autoui.logistics.dag.ExecutionProfile;
import dev.autoui.logistics.model.Availability;
import dev.autoui.logistics.registry.RegistrarClick;
import dev.autoui.logistics.registry.RegistrarConfig;
import dev.autoui.logistics.registry.RegistrarConfig.Filter;
import dev.autoui.logistics.registry.RegistrarNetwork.Op;
import dev.autoui.logistics.registry.RegistrarNetwork.Request;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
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
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static dev.autoui.logistics.registry.RegistrarRegistry.GLOBAL;

/** Server-thread registrar commands. Every physical or graph write is authorized anew. */
final class RegistrarService {
    private RegistrarService() {}

    record Authority(HostRef host, UUID consoleSession, UUID selection, ControllerRole role, ItemStack wand) {}

    record Context(ActiveGraph graph, Source source, ItemStack wand) {
        LiveLineData data() { return graph.data(); }
        PlayerLines owner() { return graph.owner(); }
        LiveLineData.Line line() { return graph.line(); }
        ProbeScope access() { return graph.scope(); }
        Authority authority() { return new Authority(graph.hostRef(), graph.sessionId(), graph.selectionId(), graph.role(), wand); }
        boolean writable() { return graph.role().canWrite(); }
        boolean matches(Request request) {
            return source == request.source() && graph.hostId().equals(request.host())
                    && Objects.equals(graph.sessionId(), request.consoleSession());
        }
        Library library() { return owner().registrar; }
        RegistrarConfig config() { return library().config(); }
        String selected() { return config().scope(line().id); }

        boolean knowsScope(String id) { return GLOBAL.equals(id) || owner().byId(id) != null; }

        void dirty() {
            library().touch();
            data().setDirty();
        }

        RegistrarSnapshot.Authority rowsAuthority() {
            return new RegistrarSnapshot.Authority(graph.hostId(), graph.hostRef().pos(), writable(), access().controllerRadius(), graph.sessionId());
        }
    }

    static String click(Context ctx, BlockPos pos, Direction side, boolean sneak, GraphWorkQueue.Compiler compiler) {
        if (ctx == null || ctx.source() != Source.WAND || !ctx.writable()) return "denied";
        if (!ctx.library().storageAvailable()) return "registry_storage_limit";
        try {
            return editBinding(ctx, pos, side, sneak, compiler);
        } catch (IllegalArgumentException rejected) {
            return diagnostic(rejected);
        }
    }

    private static String editBinding(Context ctx, BlockPos pos, Direction face, boolean sneak, GraphWorkQueue.Compiler compiler) {
        requireAvailable(ctx, pos);
        var level = ctx.access().level();
        var block = UniversalDeviceAdapter.blockId(level, pos);
        require(block != null, "unavailable");
        var at = ctx.library().at(pos);
        var found = at == null ? null : at.device();
        var config = ctx.config().state();
        var target = ctx.selected();
        var kind = RegistrarClick.choose(ctx.config().deleting(), config.rebind() != null, found != null, sneak);
        var batch = new RegistrarGraphEdits.Batch(ctx.owner(), compiler);
        if (kind == RegistrarClick.Kind.DELETE_HINT) return "delete_hint";
        if (kind == RegistrarClick.Kind.UNREGISTER) {
            require(found != null, "unavailable");
            batch.unregister(found);
            batch.commit(ctx.access());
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
            batch.commit(ctx.access());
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
        if (batch.commit(ctx.access())) ctx.dirty();
        if (destination != null) return "array_joined";
        if (found == null) return "registered";
        return sneak ? "front_updated" : "tags_updated";
    }

    static String apply(ServerPlayer player, Context ctx, Request request) {
        return apply(player, ctx, request, GraphWorkQueue.Compiler.DIRECT);
    }

    static String apply(ServerPlayer player, Context ctx, Request request, GraphWorkQueue.Compiler compiler) {
        if (ctx == null || !ctx.matches(request)) return "denied";
        var op = request.op();
        if (op == Op.SYNC) return null;
        if (!ctx.writable()) return "denied";
        if (!ctx.library().storageAvailable()) return "registry_storage_limit";
        var selected = ctx.selected();
        var target = request.scope().isEmpty() ? selected : request.scope();
        if (op == Op.SELECT_SCOPE && !request.value().isEmpty()) target = request.value();
        if (!ctx.knowsScope(target)) return "stale";
        boolean canvas = op.canvasEdit() || op == Op.COLOR || op == Op.ARRAY_CREATE;
        if (canvas != (ctx.source() == Source.CONSOLE)) return "denied";
        if (canvas && !target.equals(ctx.line().id)) return "stale";
        try {
            if (op.canvasEdit()) {
                graphEdit(ctx, request, compiler);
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

    private static void graphEdit(Context ctx, Request request, GraphWorkQueue.Compiler compiler) {
        var line = ctx.line();
        var batch = new RegistrarGraphEdits.Batch(ctx.owner(), compiler);
        Device removed = null;
        switch (request.op()) {
            case REFERENCE -> {
                var device = device(ctx, request.value());
                require(RegistrarGraphEdits.usableIn(device, line), "denied");
                requireActive(ctx, device);
                requireFree(ctx, device.pos());
                batch.attach(line, request.number(), device, false);
                if (request.number() != -1) batch.validatePlacement(ctx.access(), device.id());
            }
            case REMOVE -> {
                removed = device(ctx, request.value());
                require(RegistrarGraphEdits.usableIn(removed, line), "denied");
                if (!removed.lost()) requireAvailable(ctx, removed.pos());
                batch.detach(line, removed);
            }
            case PORT -> {
                var device = device(ctx, request.value());
                require(RegistrarGraphEdits.usableIn(device, line), "denied");
                requireActive(ctx, device);
                requireFree(ctx, device.pos());
                int index = request.number() / RegistrarPorts.MODE_COUNT, mode = request.number() % RegistrarPorts.MODE_COUNT;
                var media = RegistrarPorts.media(index);
                require(line.profile.allowedMedia().contains(media), "limit");
                var slot = RegistrarGraphEdits.find(line.dag, device.id());
                if (slot != null) {
                    for (int member : line.dag.memberIds(slot.node())) {
                        var binding = line.dag.device(slot.node(), member);
                        if (binding.lost() || device.id().equals(binding.deviceId())) continue;
                        var other = ctx.library().device(binding.deviceId());
                        require(RegistrarGraphEdits.matches(other, binding) && RegistrarGraphEdits.usableIn(other, line), "stale");
                        requireActive(ctx, other);
                        requireFree(ctx, other.pos());
                    }
                }
                batch.port(line, device, index, mode);
            }
            default -> throw new RegistrarGraphEdits.Rejected("invalid");
        }
        if (batch.commit(ctx.access())) {
            if (removed != null && removed.lost()) RegistrarGraphEdits.dropUnreferencedLosses(ctx.owner());
            ctx.dirty();
        }
    }

    static CompoundTag snapshot(Context ctx) {
        if (ctx == null || !ctx.library().storageAvailable()) return RegistrarSnapshot.empty();
        return RegistrarSnapshot.write(ctx.library(), lineNames(ctx), ctx.line().id, ctx.access().level().dimension().location(),
                device -> access(ctx.access(), device.pos()) == Availability.AVAILABLE,
                device -> RegistrarGraphEdits.refs(ctx.owner(), device), ctx.rowsAuthority());
    }

    static Map<String, String> lineNames(Context ctx) {
        var names = new LinkedHashMap<String, String>();
        ctx.owner().all().forEach(line -> names.put(line.id, line.name));
        return names;
    }

    static Context context(ServerPlayer player, Source source) {
        var stack = source == Source.WAND ? DeviceRegistrar.held(player) : null;
        var target = source == Source.WAND
                ? ControllerAccess.boundReadGraph(player, DeviceRegistrar.binding(stack))
                : ControllerAccess.activeGraph(player);
        return target == null || target.scope() == null ? null : new Context(target, source, stack);
    }

    private static boolean visible(Context ctx, String scope, Device device) {
        List<Ref> refs = device.shared() && !GLOBAL.equals(scope)
                ? RegistrarGraphEdits.refs(ctx.owner(), device) : List.of();
        return RegistrarRegistry.visibleIn(device, scope, refs);
    }

    private static Device device(Context ctx, String value) {
        var id = UUID.fromString(value);
        require(value.equals(id.toString()), "invalid");
        var device = ctx.library().device(id);
        require(device != null, "stale");
        return device;
    }

    private static void requireActive(Context ctx, Device device) {
        requireAvailable(ctx, device.pos());
        require(!device.lost() && device.block().equals(UniversalDeviceAdapter.blockId(ctx.access().level(), device.pos())),
                "unavailable");
    }

    static Availability access(ProbeScope scope, BlockPos pos) {
        return UniversalDeviceAdapter.containerAccessQuietly(scope, pos);
    }

    private static void requireAvailable(Context ctx, BlockPos pos) {
        var scope = ctx.access();
        var anchor = ctx.graph().hostRef().pos();
        int radius = scope.controllerRadius();
        require(scope.canWrite(), "denied");
        require(ControllerAccess.inRange(anchor, pos, radius), "outside_range");
        if (scope.check(pos) == Availability.AVAILABLE) {
            var partner = UniversalDeviceAdapter.connectedChestPartner(scope.level(), pos);
            require(partner == null || ControllerAccess.inRange(anchor, partner, radius), "outside_range");
        }
        var access = access(scope, pos);
        require(access == Availability.AVAILABLE, access == Availability.INACCESSIBLE ? "denied" : "unavailable");
    }

    private static void requireFree(Context ctx, BlockPos pos) {
        require(!ctx.owner().nativeBound(pos, null), "occupied");
        var partner = UniversalDeviceAdapter.connectedChestPartner(ctx.access().level(), pos);
        require(partner == null || ctx.library().at(partner) == null && !ctx.owner().nativeBound(partner, null), "occupied");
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
        feedback(player, key, ExecutionProfile.DEFAULT.controllerRadius());
    }

    static void feedback(ServerPlayer player, String key, int radius) {
        if (key == null) return;
        var translation = switch (key) {
            case "throttled", "edit_reply_unknown" -> "autoui.dag.status." + key;
            default -> "autoui.registrar.feedback." + key;
        };
        var message = "outside_range".equals(key) ? Component.translatable(translation, radius) : Component.translatable(translation);
        if ("type_mismatch".equals(key) || "horizontal_only".equals(key)) message.withStyle(ChatFormatting.RED);
        player.displayClientMessage(message, true);
    }

    private static String diagnostic(IllegalArgumentException error) {
        if (error instanceof DagGraph.CompileLimitExceeded) return "compile_budget";
        if (error instanceof DagGraphCodec.StorageLimitExceeded) return "limit";
        var reason = error.getMessage();
        if (reason == null) return "invalid";
        if (error instanceof RegistrarGraphEdits.Rejected) return reason;
        if (reason.equals("limit") || reason.contains("exceeds limit")) return "limit";
        if (reason.contains("held") || reason.contains("pending") || reason.contains("transit")) return "held";
        return "invalid";
    }

}
