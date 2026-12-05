package dev.autoui.client;

import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.Snapshot;
import net.minecraft.network.chat.Component;

final class FactoryScreen extends LiveLineScreen {
    FactoryScreen(ControllerScreenSession session) { super(session); }

    @Override
    protected void copyBlueprint(Snapshot state) {
        String json;
        try {
            json = WorkflowBlueprint.fromSnapshot(state.selection().name(), state).toCompactJson();
        } catch (IllegalArgumentException invalidBinding) {
            hint(Component.translatable("autoui.blueprint.export_unavailable"));
            return;
        }
        var result = WorkflowBlueprint.decode(json, minecraft.level.registryAccess());
        if (!result.isSuccess()) {
            var error = result.errors().getFirst();
            hint(Component.translatable("autoui.blueprint.invalid", error.code().name(), error.path(), error.message()));
            return;
        }
        BlueprintPreviewScreen.export(result.blueprint(), json);
        hint(Component.translatable("autoui.blueprint.copied"));
    }

    @Override
    protected void openPreview(LineSelection line) {
        BlueprintPreviewScreen.open(this, theme, line);
    }
}
