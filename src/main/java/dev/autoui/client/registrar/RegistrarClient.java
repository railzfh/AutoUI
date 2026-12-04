package dev.autoui.client.registrar;

import dev.autoui.client.dag.DagScreen;
import dev.autoui.client.highlight.CanvasLocator;
import dev.autoui.client.highlight.WorldDeviceMark;
import dev.autoui.client.highlight.WorldHighlighter;
import dev.autoui.item.DeviceRegistrar;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.PagedWire;
import dev.autoui.logistics.registry.RegistrarNetwork;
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
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.level.Level;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class RegistrarClient {
    private static final boolean JADE = ModList.get().isLoaded("jade");
    private static ClientLevel level;
    private static ClientPacketListener connection;
    private static LocalPlayer player;
    private static RegistrarNetwork.Response packet;
    private static RegistrarView view;
    private static Map<Integer, String> arrayNames = Map.of();
    private static String liveLine;
    private static RegistrarSync reads = new RegistrarSync();
    private static Component feedback;
    private static long feedbackUntil;

    public record HudDevice(ResourceLocation block, String ownerName, boolean global, int rgb, List<String> tags,
                            String arrayName) {}

    private record Aim(BlockPos pos, ResourceLocation block) {}

    private RegistrarClient() {}

    public static boolean available() {
        return supports(Minecraft.getInstance().getConnection());
    }

    private static boolean supports(ClientPacketListener listener) {
        return listener != null && NetworkRegistry.hasChannel(listener, RegistrarNetwork.Request.ID.id())
                && NetworkRegistry.hasChannel(listener, PagedWire.Page.ID.id());
    }

    public static void tick(Minecraft client) {
        var listener = client.getConnection();
        var local = client.player;
        if (client.level == null || local == null || !local.isAlive() || local.isSpectator() || !supports(listener)) {
            if (level != null || RegistrarNetwork.received() != null) reset();
            return;
        }
        if (client.level != level || local != player || listener != connection) {
            if (level != null) reset();
            level = client.level;
            player = local;
            connection = listener;
        }
        var dimension = level.dimension().location().toString();
        var current = RegistrarNetwork.received();
        boolean viewChanged = false;
        if (current != packet) {
            if (!Objects.equals(current, packet)) {
                var received = current == null ? null : RegistrarView.read(current.state());
                var next = received != null && received.dimension().equals(dimension) ? received : null;
                viewChanged = view != next;
                view = next;
            }
            packet = current;
        }
        var line = currentLine();
        boolean lineChanged = !Objects.equals(line, liveLine);
        liveLine = line;
        if (lineChanged && (view == null || !Objects.equals(line, view.line()))) reads.request();
        if (viewChanged || lineChanged) {
            var displayLine = displayLine(view);
            arrayNames = view == null ? Map.of() : view.arrayNames(displayLine);
            WorldHighlighter.showDevices(view == null ? List.of() : view.worldMarks(dimension, displayLine));
        }
        var registrar = DeviceRegistrar.ITEM.get();
        boolean holdingRegistrar = player.getMainHandItem().is(registrar) || player.getOffhandItem().is(registrar);
        if (RegistrarNetwork.takeOpen() && view != null && holdingRegistrar) client.setScreen(new DeviceRegistrarScreen());

        var aim = JADE ? aim(client) : null;
        boolean hud = aim != null && view != null && view.activeAt(dimension, aim.pos(), aim.block()) != null;
        boolean ongoing = hud || view != null && view.highlight()
                || client.screen instanceof DeviceRegistrarScreen || client.screen instanceof DagScreen
                || holdingRegistrar;
        if (reads.tick(ongoing, aim == null ? null : aim.pos(), player.blockPosition(),
                player.getMainHandItem().get(DataComponents.CUSTOM_NAME))) {
            send(new RegistrarNetwork.Request(RegistrarNetwork.Op.SYNC, line == null ? RegistrarView.GLOBAL : line,
                    "", 0, RegistrarNetwork.NO_VIEW));
            reads.sent();
        }
    }

    private static void reset() {
        RegistrarNetwork.clear();
        if (level != null) WorldHighlighter.showDevices(List.of());
        level = null;
        player = null;
        connection = null;
        packet = null;
        view = null;
        liveLine = null;
        arrayNames = Map.of();
        reads = new RegistrarSync();
        feedback = null;
    }

    static RegistrarView view() {
        var client = Minecraft.getInstance();
        return level == client.level && player == client.player && connection == client.getConnection()
                && player != null && player.isAlive() && !player.isSpectator() ? view : null;
    }

    static String currentLine() {
        var live = LiveLineNetwork.snapshot();
        return live == null ? null : live.lineId();
    }

    private static String displayLine(RegistrarView snapshot) {
        return liveLine != null ? liveLine : snapshot == null ? null : snapshot.line();
    }

    public static void sync() { reads.request(); }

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

    static void locateLost(String id) {
        var snapshot = view();
        var target = snapshot == null ? null : snapshot.locateLost(id);
        if (target != null) CanvasLocator.locateDevice(Minecraft.getInstance(), target.mark(), target.label());
    }

    /** Member zero is the primary. Minus one locates the whole node, including the primary. */
    public static List<WorldDeviceMark> locateMarks(String line, int node, int member) {
        var snapshot = view();
        return snapshot == null ? List.of() : snapshot.locateMarks(line, node, member);
    }

    public static HudDevice hudDevice(Level tooltipLevel, BlockPos pos, ResourceLocation block) {
        var snapshot = view();
        if (snapshot == null || tooltipLevel != level) return null;
        return snapshot.hudDevice(snapshot.dimension(), pos, block, displayLine(snapshot));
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

    static void send(RegistrarCommand command) {
        if (view() != null && packet != null && available()) {
            send(new RegistrarNetwork.Request(RegistrarNetwork.Op.valueOf(command.operation()), command.scope(),
                    command.value(), command.number(), packet.view()));
            if (RegistrarNetwork.Op.CLEAR.name().equals(command.operation())) WorldHighlighter.clearPins();
        }
    }

    private static void send(RegistrarNetwork.Request request) {
        RegistrarNetwork.send(request, NetworkRegistry.hasChannel(connection, RegistrarNetwork.ExpandedRequest.ID.id()));
    }
}
