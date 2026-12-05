package dev.autoui.client;

import dev.autoui.logistics.ControllerRole;
import dev.autoui.logistics.HostToken;
import dev.autoui.logistics.LiveLineNetwork;
import dev.autoui.logistics.LiveLineNetwork.Action;
import dev.autoui.logistics.LiveLineNetwork.HostView;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** The console and its child screens share the one token issued on open. */
public abstract class ControllerScreen extends Screen {
    private final ControllerScreenSession session;
    private final ControllerScreen parent;
    private boolean navigating, retired;
    private int syncTicks;

    ControllerScreen(Component title, ControllerScreenSession session) {
        super(title);
        this.session = session;
        this.parent = null;
    }

    protected ControllerScreen(Component title, ControllerScreen parent) {
        super(title);
        this.session = parent.session;
        this.parent = parent;
    }

    protected final HostToken hostToken() { return session.token(); }
    protected final boolean hasBoundToken() { return session.active(LiveLineNetwork.hostToken()); }
    protected final void closeSession() { session.close(); }

    private boolean displayed() {
        var client = Minecraft.getInstance();
        return !retired && client.screen == this && AutoUiClient.inLocateWorld(client);
    }

    protected final boolean isSessionScreen() { return displayed() && hasBoundToken(); }

    protected final ControllerRole currentRole() {
        var host = LiveLineNetwork.host();
        return session.role(displayed(), LiveLineNetwork.hostToken(), host == null ? null : host.token(),
                host == null ? ControllerRole.DENIED : host.role());
    }

    protected final HostView hostView() { return currentRole().canRead() ? LiveLineNetwork.host() : null; }

    protected final Snapshot liveSnapshot() {
        var live = LiveLineNetwork.snapshot();
        return currentRole().canRead() && live != null && live.host() != null && hostToken().equals(live.host().token())
                ? live : null;
    }

    protected final void syncHost() {
        // An empty denial still belongs to this token and can recover on a later poll.
        if (isSessionScreen()) AutoUiClient.send(hostToken(), Action.SYNC, null);
    }

    protected final void sendAction(Action action, String line) {
        var role = currentRole();
        boolean allowed = switch (action) {
            case SYNC, PREV_LINE, NEXT_LINE -> role.canRead();
            default -> role.canWrite();
        };
        if (allowed) AutoUiClient.send(hostToken(), action, line);
    }

    protected final boolean canLocateInWorld() { return currentRole().canRead() && AutoUiClient.inHostWorld(hostToken()); }

    protected final void showChild(Screen child) {
        if (currentRole().canRead()) navigate(child);
    }

    private void navigate(Screen destination) {
        navigating = destination != null;
        try {
            Minecraft.getInstance().setScreen(destination);
        } finally {
            navigating = false;
        }
    }

    @Override public void tick() { if (++syncTicks % 20 == 0) syncHost(); }
    @Override public boolean isPauseScreen() { return false; }

    @Override public void onClose() {
        var client = Minecraft.getInstance();
        if (client.screen != this) return;
        navigate(displayed() && hasBoundToken() && parent != null && !parent.retired ? parent : null);
        if (client.screen != this) retired = true;
    }

    @Override public void removed() {
        if (!navigating) {
            retired = true;
            closeSession();
        }
    }
}
