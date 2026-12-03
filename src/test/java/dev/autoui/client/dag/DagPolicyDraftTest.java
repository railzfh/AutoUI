package dev.autoui.client.dag;

import dev.autoui.logistics.dag.EdgeRole;
import dev.autoui.logistics.dag.MediaType;
import dev.autoui.logistics.dag.ThresholdRule;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DagPolicyDraftTest {
    @Test
    void percentagePresetsAndFineAdjustmentStayWithinOneToNinetyNine() {
        var draft = new DagPolicyDraft(EdgeRole.FEEDBACK);
        assertEquals(ThresholdRule.NONE, draft.threshold());
        draft.cycleMode();
        assertEquals(List.of(25, 50, 75), draft.presets(MediaType.FLUID));
        draft.amount("75");
        draft.adjust(1);
        assertEquals(new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.PERCENT, 76), draft.threshold());
        draft.amount("99");
        draft.adjust(1);
        assertEquals(99, draft.threshold().value());
        draft.amount("1");
        draft.adjust(-1);
        assertEquals(1, draft.threshold().value());
        assertFalse(draft.acceptsAmount("0"));
        assertFalse(draft.acceptsAmount("100"));
    }

    @Test
    void absolutePresetAndEditingUseAnExplicitAmountInTheEdgeMedium() {
        var draft = new DagPolicyDraft(EdgeRole.NORMAL);
        draft.cycleMode();
        draft.cycleUnit(MediaType.ENERGY);
        assertEquals(List.of(256, 1024, 4096), draft.presets(MediaType.ENERGY));
        assertEquals(new ThresholdRule(ThresholdRule.Mode.TARGET_BELOW, ThresholdRule.Unit.ABSOLUTE, 1024), draft.threshold());
        assertFalse(draft.acceptsAmount("-1"));
        assertFalse(draft.acceptsAmount("2147483648"));
        draft.amount("2147483647");
        draft.adjust(1);
        assertEquals(Integer.MAX_VALUE, draft.threshold().value());
        draft.amount("");
        assertNull(draft.threshold(), "a blank edit field cannot be applied");
    }
}
