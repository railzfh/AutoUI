package dev.autoui.client.registrar;

import com.mojang.logging.LogUtils;
import dev.autoui.client.dag.DagScreen;
import dev.autoui.client.highlight.CanvasLocator;
import dev.autoui.client.highlight.WorldDeviceMark;
import dev.autoui.client.highlight.WorldHighlighter;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.ControllerAccess.HostRef;
import dev.autoui.logistics.FactoryController;
import dev.autoui.logistics.HostToken;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.PagedWire;
import dev.autoui.logistics.RegistrarSessions.DeviceRead;
import dev.autoui.logistics.WandRangeNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork.Source;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public final class RegistrarClient {
    private static final Logger LOG = LogUtils.getLogger();
    private static final boolean JADE = ModList.get().isLoaded("jade");
    private static ClientLevel level;
    private static ClientPacketListener connection;
    private static LocalPlayer player;
    private static Lane console = new Lane(Source.CONSOLE), wand = new Lane(Source.WAND);
    private static Map<Integer, String> arrayNames = Map.of();
    private static String liveLine;
    private static int markedRadius;
    private static Component feedback;
    private static long feedbackUntil;
    private static WandVisualPreferences preferences;

    public record HudDevice(ResourceLocation block, String ownerName, boolean global, int rgb, List<String> tags,
                            String arrayName) {}

    private record Aim(BlockPos pos, ResourceLocation block) {}

    private static final class Lane {
        final Source source;
        final RegistrarSync reads = new RegistrarSync();
        Object authority;
        RegistrarNetwork.Response packet;
        RegistrarView view;
        RegistrarView.Inspection localInspection;
        Object markedAuthority;
        RegistrarView markedView;

        Lane(Source source) { this.source = source; }

        boolean read(Object expected) {
            var received = RegistrarNetwork.received(source);
            boolean changed = !Objects.equals(expected, authority);
            if (changed) {
                authority = expected;
                localInspection = null;
                reads.request();
            }
            if (received == packet && !changed) return false;
            if (!changed && received != null && received.equals(packet)) {
                packet = received;
                return true;
            }
            packet = received;
            var next = received == null ? null : RegistrarView.read(received.state());
            var previous = view;
            view = authorized(next, expected) ? next : null;
            if (view == null || previous != null && previous.authority().writable() != view.authority().writable()) {
                localInspection = null;
            }
            return true;
        }

        private static boolean authorized(RegistrarView view, Object expected) {
            if (view == null || view.authority() == null) return false;
            var auth = view.authority();
            return switch (expected) {
                case HostRef ref -> auth.consoleSession() == null && auth.host().equals(ref.hostId())
                        && auth.anchor().equals(ref.pos()) && view.dimension().equals(ref.dimension().location().toString());
                case HostToken token -> token.sessionId().equals(auth.consoleSession()) && token.hostId().equals(auth.host())
                        && view.dimension().equals(token.dimension().toString());
                case null, default -> false;
            };
        }
    }

    private RegistrarClient() {}

    public static boolean available() {
        return supports(Minecraft.getInstance().getConnection());
    }

    private static boolean supports(ClientPacketListener listener) {
        return listener != null && NetworkRegistry.hasChannel(listener, RegistrarNetwork.Request.ID.id())
                && NetworkRegistry.hasChannel(listener, PagedWire.Page.ID.id());
    }

    private static Lane lane(Source source) { return source == Source.WAND ? wand : console; }

    static Object authority(Source source) {
        if (source == Source.CONSOLE) return LiveLineNetwork.hostToken();
        var client = Minecraft.getInstance();
        if (client.player == null || client.level == null) return null;
        var ref = DeviceRegistrar.binding(DeviceRegistrar.held(client.player));
        return ref != null && ref.dimension().equals(client.level.dimension()) ? ref : null;
    }

    public static void tick(Minecraft client) {
        var listener = client.getConnection();
        var local = client.player;
        if (client.level == null || local == null || !local.isAlive() || local.isSpectator() || !supports(listener)) {
            if (level != null) reset();
            return;
        }
        if (client.level != level || local != player || listener != connection) {
            if (level != null) reset();
            level = client.level;
            player = local;
            connection = listener;
        }
        boolean consoleChanged = console.read(authority(Source.CONSOLE));
        var held = authority(Source.WAND);
        WandRangeNetwork.retain(held instanceof HostRef ref ? ref : null);
        boolean wandChanged = wand.read(held);
        var line = currentLine();
        boolean lineChanged = !Objects.equals(line, liveLine);
        liveLine = line;
        if (lineChanged) console.reads.request();
        if (consoleChanged || lineChanged) arrayNames = console.view == null ? Map.of() : console.view.arrayNames(console.view.line());
        if (RegistrarNetwork.takeOpen() && client.screen == null && view(Source.WAND) != null)
            client.setScreen(new DeviceRegistrarScreen());

        var source = displaySource(client);
        if (consoleChanged || console.markedView != view(Source.CONSOLE)) refreshMarks(Source.CONSOLE);
        if (wandChanged || wand.markedView != view(Source.WAND)) refreshMarks(Source.WAND);
        int radius = wand.authority instanceof HostRef ref ? currentWandRadius(ref) : 0;
        if (wandChanged || markedRadius != radius) refreshController();

        var aim = JADE ? aim(client) : null;
        poll(console, source == Source.CONSOLE ? aim : null, client.screen instanceof DagScreen
                || client.screen instanceof DeviceRegistrarScreen screen && screen.source() == Source.CONSOLE
                || console.view != null && console.view.highlight());
        poll(wand, source == Source.WAND ? aim : null, wand.authority != null);
    }

    private static Source displaySource(Minecraft client) {
        if (client.screen instanceof DeviceRegistrarScreen screen) return screen.source();
        if (client.screen instanceof DagScreen) return Source.CONSOLE;
        return client.player != null && DeviceRegistrar.binding(DeviceRegistrar.held(client.player)) != null
                ? Source.WAND : Source.CONSOLE;
    }

    private static void poll(Lane lane, Aim aim, boolean ongoing) {
        if (lane.authority == null) return;
        if (!lane.reads.tick(ongoing, aim == null ? null : aim.pos(), player.blockPosition(),
                player.getMainHandItem().get(DataComponents.CUSTOM_NAME))) return;
        transmit(lane, RegistrarNetwork.Op.SYNC, "", "", 0, RegistrarNetwork.NO_VIEW);
        lane.reads.sent();
    }

    private static void reset() {
        RegistrarNetwork.clear();
        WandRangeNetwork.clear();
        for (var source : Source.values()) WorldHighlighter.showDevices(source, List.of());
        WorldHighlighter.clearPins();
        WorldHighlighter.showController(null, 0, false, false);
        level = null;
        player = null;
        connection = null;
        console = new Lane(Source.CONSOLE);
        wand = new Lane(Source.WAND);
        liveLine = null;
        markedRadius = 0;
        arrayNames = Map.of();
        feedback = null;
    }

    static RegistrarView view() { return view(Source.CONSOLE); }

    static RegistrarView view(Source source) {
        var client = Minecraft.getInstance();
        var lane = lane(source);
        return level == client.level && player == client.player && connection == client.getConnection()
                && player != null && player.isAlive() && !player.isSpectator() && lane.packet == RegistrarNetwork.received(source)
                && Objects.equals(lane.authority, authority(source)) && localHostMatches(lane.view) ? lane.view : null;
    }

    private static boolean localHostMatches(RegistrarView view) {
        if (view == null) return false;
        var auth = view.authority();
        if (!view.dimension().equals(level.dimension().location().toString()) || !level.hasChunkAt(auth.anchor())) return true;
        return level.getBlockEntity(auth.anchor()) instanceof FactoryController.Entity entity && auth.host().equals(entity.controllerId());
    }

    public static boolean worldViewCurrent(Source source) { return view(source) != null; }

    public static int currentWandRadius(HostRef ref) {
        var client = Minecraft.getInstance();
        return level == client.level && player == client.player && connection == client.getConnection()
                && player != null && player.isAlive() && !player.isSpectator() && ref.equals(authority(Source.WAND))
                ? WandRangeNetwork.radius(ref) : 0;
    }

    public static boolean showInspection(Source source) { return source == displaySource(Minecraft.getInstance()); }

    public static boolean hudContextReady() { return view(displaySource(Minecraft.getInstance())) != null; }

    private static void refreshMarks(Source source) {
        var lane = lane(source);
        var snapshot = view(source);
        var identity = snapshot == null ? null : authority(source);
        if (!Objects.equals(lane.markedAuthority, identity)) WorldHighlighter.clearPins(source);
        lane.markedAuthority = identity;
        lane.markedView = snapshot;
        var inspection = lane.localInspection;
        if (inspection == null && source == Source.WAND && snapshot != null && !snapshot.authority().writable()) {
            inspection = new RegistrarView.Inspection(false, snapshot.scope(), "ALL", "");
        }
        WorldHighlighter.showDevices(source, snapshot == null ? List.of() : snapshot.worldMarks(level.dimension().location().toString(),
                snapshot.line(), inspection));
    }

    static String currentLine() {
        var live = LiveLineNetwork.snapshot();
        return live == null ? null : live.lineId();
    }

    public static void sync() { console.reads.request(); }

    public static Integer canvasColor(String line) {
        var snapshot = view();
        var scope = snapshot == null ? null : snapshot.scope(line);
        return scope == null ? null : scope.color();
    }

    public static String arrayName(int node) {
        return view() == null ? null : arrayNames.get(node);
    }

    public static int canvasArray(String line, int node) {
        var snapshot = view();
        var device = snapshot == null ? null : snapshot.binding(line, node, 0);
        return device == null ? -1 : device.reference(line).array();
    }

    static void locateLost(Source source, String id) {
        var snapshot = view(source);
        var target = snapshot == null ? null : snapshot.locateLost(id);
        if (target != null && level.dimension().location().toString().equals(snapshot.dimension())) {
            refreshMarks(source);
            CanvasLocator.locateDevice(Minecraft.getInstance(), source, target.mark(), target.label());
        }
    }

    /** Member zero is the primary. Minus one locates the whole node, including the primary. */
    public static List<WorldDeviceMark> locateMarks(String line, int node, int member) {
        var snapshot = view();
        return snapshot == null ? List.of() : snapshot.locateMarks(line, node, member);
    }

    public static HudDevice hudDevice(Level tooltipLevel, BlockPos pos, ResourceLocation block, DeviceRead proof) {
        var snapshot = view(displaySource(Minecraft.getInstance()));
        if (proof == null || snapshot == null || tooltipLevel != level || !level.hasChunkAt(pos)
                || !snapshot.authority().host().equals(proof.host())
                || !Objects.equals(snapshot.authority().consoleSession(), proof.consoleSession())
                || !snapshot.line().equals(proof.line())
                || proof.consoleSession() != null && !snapshot.line().equals(currentLine())
                || !level.dimension().location().toString().equals(snapshot.dimension())) return null;
        var row = snapshot.activeAt(snapshot.dimension(), pos, block);
        if (row == null || !row.id().equals(proof.device().toString())) return null;
        return snapshot.hudDevice(snapshot.dimension(), pos, block, snapshot.line());
    }

    private static Aim aim(Minecraft client) {
        if (client.screen != null || client.getOverlay() != null || client.options.hideGui
                || !client.options.getCameraType().isFirstPerson()
                || !(client.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return null;
        var pos = hit.getBlockPos();
        if (!client.level.hasChunkAt(pos)) return null;
        var state = client.level.getBlockState(pos);
        return state.isAir() ? null : new Aim(pos, BuiltInRegistries.BLOCK.getKey(state.getBlock()));
    }

    public static void feedback(Component message) {
        if (RegistrarNetwork.isFeedback(message)) {
            feedback = message;
            feedbackUntil = Util.getMillis() + 4_500;
        }
    }

    public static Component feedback() { return Util.getMillis() < feedbackUntil ? feedback : null; }

    static boolean currentCanvas(String line) {
        var snapshot = view();
        return snapshot != null && line.equals(currentLine()) && line.equals(snapshot.line()) && snapshot.scope(line) != null;
    }

    static void send(Source source, RegistrarCommand command) {
        var snapshot = view(source);
        if (snapshot != null && snapshot.authority().writable() && available()) {
            var lane = lane(source);
            transmit(lane, RegistrarNetwork.Op.valueOf(command.operation()), command.scope(), command.value(), command.number(),
                    lane.packet.view());
            if (RegistrarNetwork.Op.CLEAR.name().equals(command.operation())) WorldHighlighter.clearPins(source);
        }
    }

    private static void transmit(Lane lane, RegistrarNetwork.Op op, String scope, String value, int number, UUID view) {
        var request = switch (lane.authority) {
            case HostToken token -> new RegistrarNetwork.Request(op, scope, value, number, view, lane.source, token.hostId(), token.sessionId());
            case HostRef ref -> new RegistrarNetwork.Request(op, scope, value, number, view, lane.source, ref.hostId(), null);
            default -> throw new IllegalStateException("No registrar authority");
        };
        RegistrarNetwork.send(request, NetworkRegistry.hasChannel(connection, RegistrarNetwork.ExpandedRequest.ID.id()));
    }

    static RegistrarView.Inspection visitorInspection() { return wand.localInspection; }

    static void visitorInspection(RegistrarView.Inspection inspection) {
        if (view(Source.WAND) == null) return;
        wand.localInspection = inspection;
        refreshMarks(Source.WAND);
    }

    static WandVisualPreferences preferences() {
        if (preferences != null) return preferences;
        try {
            preferences = WandVisualPreferences.load(preferencePath());
        } catch (IOException | IllegalArgumentException e) {
            LOG.warn("Cannot read AutoUI registrar overlay preferences", e);
            preferences = WandVisualPreferences.DEFAULT;
        }
        return preferences;
    }

    static void preferences(WandVisualPreferences next) {
        preferences = next;
        try {
            next.save(preferencePath());
        } catch (IOException e) {
            LOG.warn("Cannot save AutoUI registrar overlay preferences", e);
        }
        refreshController();
    }

    private static Path preferencePath() { return FMLPaths.CONFIGDIR.get().resolve("autoui-registrar.properties"); }

    private static void refreshController() {
        var ref = wand.authority instanceof HostRef host ? host : null;
        markedRadius = ref == null ? 0 : currentWandRadius(ref);
        if (markedRadius == 0) {
            WorldHighlighter.showController(null, 0, false, false);
        } else {
            var prefs = preferences();
            WorldHighlighter.showController(ref, markedRadius, prefs.controller(), prefs.range());
        }
    }
}
