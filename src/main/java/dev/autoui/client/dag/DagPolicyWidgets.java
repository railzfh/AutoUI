package dev.autoui.client.dag;

import dev.autoui.client.dag.DagEditor.Mode;
import dev.autoui.logistics.DagNetwork.Op;
import dev.autoui.logistics.DagNetwork.Request;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule.Unit;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

import static dev.autoui.client.UiTheme.Color.MUTED;
import static dev.autoui.client.UiTheme.Color.TEXT;
import static dev.autoui.client.dag.DagText.*;
import static dev.autoui.logistics.dag.DagGraph.MAX_PRIORITY;

final class DagPolicyWidgets {
    private final DagScreen screen;
    private final DagEditor editor;
    private final DagButton role, priority, mode, unit, minus, plus, apply;
    private final EditBox amount;
    private final List<DagButton> presets = new ArrayList<>(3);

    DagPolicyWidgets(DagScreen screen, DagEditor editor, DagLayout.PolicyControls rows) {
        this.screen = screen;
        this.editor = editor;
        role = screen.control(rows.role().getFirst(), Component.empty(), () -> change(editor::cyclePolicyRole), "policy.role_tip");
        priority = screen.control(rows.role().getLast(), Component.empty(), () -> change(() -> editor.policy().cyclePriority()), null);
        mode = screen.control(rows.mode().getFirst(), Component.empty(), () -> change(() -> editor.policy().cycleMode()), null);
        unit = screen.control(rows.mode().getLast(), Component.empty(),
                () -> change(() -> editor.policy().cycleUnit(medium())), "policy.unit_tip");
        minus = screen.control(rows.amount().getFirst(), Component.literal("-"), () -> adjust(-1), "policy.decrease");
        plus = screen.control(rows.amount().getLast(), Component.literal("+"), () -> adjust(1), "policy.increase");
        amount = screen.field(rows.amount().get(1), t("policy.amount"));
        amount.setMaxLength(10);
        amount.setFilter(value -> editor.policy() != null && editor.policy().acceptsAmount(value));
        amount.setResponder(value -> change(() -> editor.policy().amount(value)));
        for (int i = 0; i < rows.presets().size(); i++) {
            int index = i;
            var preset = screen.control(rows.presets().get(i), Component.empty(),
                    () -> change(() -> editor.policy().amount(editor.policy().presets(medium()).get(index).toString())),
                    "policy.preset");
            preset.padding = 2;
            presets.add(preset);
        }
        apply = screen.control(rows.apply(), t("policy.apply"), () -> screen.send(policyRequest()), null);
    }

    void update(boolean ready) {
        var draft = editor.policy();
        boolean visible = draft != null;
        boolean enabled = visible && draft.enabled();
        role.show(visible, ready && editor.hasRoleChoice());
        priority.show(visible, ready);
        mode.show(visible, ready);
        for (var button : List.of(unit, minus, plus)) button.show(visible, enabled && ready);
        for (var preset : presets) preset.show(enabled, ready);
        apply.show(visible, ready && policyRequest() != null);
        amount.setVisible(enabled);
        amount.active = enabled && ready;
        amount.setEditable(amount.active);
        if (!amount.active && screen.getFocused() == amount) screen.setFocused(null);
        if (!visible) return;
        role.setMessage(policyRole(draft.role()));
        priority.setMessage(t("policy.priority", draft.priority()));
        priority.tooltip(t("policy.priority_tip", draft.priority(), MAX_PRIORITY));
        mode.setMessage(policyMode(draft.mode()));
        mode.tooltip(policyModeTip(draft.mode()));
        unit.setMessage(enabled ? policyUnit(draft.unit(), medium()) : Component.literal("-"));
        amount.setTextColor(screen.c(TEXT));
        amount.setTextColorUneditable(screen.c(MUTED));
        if (enabled && !amount.getValue().equals(draft.amount())) amount.setValue(draft.amount());
        var choices = draft.presets(medium());
        for (int i = 0; i < presets.size(); i++) {
            presets.get(i).setMessage(Component.literal(choices.get(i) + (draft.unit() == Unit.PERCENT ? "%" : "")));
        }
    }

    private MediaType medium() { return editor.edge() == null ? editor.activeMedia() : editor.edge().type(); }

    private Request policyRequest() {
        return editor.request(Op.SET_POLICY);
    }

    boolean submitAmount() {
        if (!amount.isFocused()) return false;
        if (apply.active) screen.send(policyRequest());
        return true;
    }

    private void adjust(int delta) { change(() -> editor.policy().adjust(delta)); }

    private void change(Runnable action) {
        if (screen.writable() && editor.policy() != null) {
            action.run();
            screen.updateControls();
        }
    }
}
