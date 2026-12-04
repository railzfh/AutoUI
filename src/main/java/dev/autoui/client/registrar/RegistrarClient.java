package dev.autoui.client.registrar;

import dev.autoui.client.highlight.WorldHighlighter;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.registry.RegistrarNetwork;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class RegistrarClient {
    private static final int SYNC_INTERVAL = 40;
    private static ClientLevel level;
    private static CompoundTag packet;
    private static RegistrarView view;
    private static Map<Integer, String> arrayNames = Map.of();
    private static String liveLine;
    private static int syncIn, readIn;
    private static Component feedback;
    private static long feedbackUntil;

    private RegistrarClient() {}

    public static boolean available() {
        var connection = Minecraft.getInstance().getConnection();
        return connection != null && NetworkRegistry.hasChannel(connection, RegistrarNetwork.Request.ID.id())
                && NetworkRegistry.hasChannel(connection, RegistrarNetwork.Response.ID.id());
    }

    public static void tick(Minecraft client) {
        boolean levelChanged = client.level != level;
        if (levelChanged) {
            level = client.level;
            view = null;
            arrayNames = Map.of();
            liveLine = null;
            syncIn = readIn = 0;
            feedback = null;
        }
        if (level == null || client.player == null || !available()) {
            if (packet != null || levelChanged) RegistrarNetwork.clear();
            packet = null;
            if (levelChanged) WorldHighlighter.showRegistry(List.of());
            return;
        }
        boolean open = RegistrarNetwork.takeOpen();
        var line = currentLine();
        boolean lineChanged = !Objects.equals(line, liveLine);
        boolean poll = open || levelChanged || lineChanged || --readIn <= 0;
        var current = poll ? RegistrarNetwork.snapshot() : packet;
        if (poll) readIn = 4;
        boolean packetChanged = !Objects.equals(packet, current);
        if (open || packetChanged || lineChanged || levelChanged) {
            var dimension = level.dimension().location().toString();
            if (open || packetChanged) {
                packet = current;
                var received = RegistrarView.read(current);
                view = received == null || !received.dimension().isEmpty() && !dimension.equals(received.dimension())
                        ? null : received;
            }
            if (lineChanged) syncIn = 0;
            liveLine = line;
            arrayNames = view == null || line == null ? Map.of() : view.arrayNames(line);
            WorldHighlighter.showRegistry(view == null ? List.of()
                    : view.highlightTargets(dimension, view.line().isEmpty() ? line : view.line()));
        }
        if (open) client.setScreen(new RegistrarScreen());
        if (syncIn > 0) syncIn--;
        if (syncIn == 0 && (lineChanged || levelChanged || view == null || view.highlight()
                || client.screen instanceof RegistrarScreen)) sync();
    }

    static RegistrarView view() { return view; }

    static String currentLine() {
        var live = LiveLineNetwork.snapshot();
        return live == null ? null : live.lineId();
    }

    public static void sync() {
        if (!available()) return;
        var line = currentLine();
        RegistrarNetwork.send("SYNC", line == null ? RegistrarView.GLOBAL : line, "", 0);
        syncIn = SYNC_INTERVAL;
    }

    public static Integer canvasColor(String line) {
        var scope = view == null ? null : view.scope(line);
        return scope == null ? null : scope.color();
    }

    public static String arrayName(int node) { return arrayNames.get(node); }

    public static void feedback(Component message) {
        if (message.getContents() instanceof TranslatableContents text && text.getKey().startsWith("autoui.registrar.feedback.")) {
            feedback = message;
            feedbackUntil = Util.getMillis() + 4_500;
        }
    }

    public static Component feedback() { return Util.getMillis() < feedbackUntil ? feedback : null; }

    static boolean currentCanvas(String line) {
        return level != null && view != null && line.equals(currentLine()) && line.equals(view.line()) && view.scope(line) != null;
    }

    static void send(RegistrarCommand command) {
        if (level != null && view != null && available()) {
            RegistrarNetwork.send(command.operation(), command.scope(), command.value(), command.number());
            readIn = 0;
        }
    }
}
