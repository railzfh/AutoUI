package dev.autoui.client.dag;

import com.google.gson.JsonParser;
import dev.autoui.logistics.DagNetwork.EdgeView;
import dev.autoui.logistics.DagNetwork.Reply;
import dev.autoui.logistics.EdgeDiagnostic;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.autoui.logistics.EdgeDiagnostic.State.*;
import static dev.autoui.logistics.dag.MediaType.*;
import static org.junit.jupiter.api.Assertions.*;

class DagXrayUiTest {
    @Test
    void dedicatedStripDoesNotOverlapExistingControlsOrCanvas() {
        for (int width : new int[] {234, 320, 427, 640}) {
            var frame = DagLayout.frame(width, 240);
            var fitted = DagXray.fit(frame);
            var controls = DagXray.controls(frame, width);
            assertEquals(frame.inspector(), fitted.inspector());
            assertEquals(frame.toolbar(), fitted.toolbar());
            assertEquals(frame.footer(), fitted.footer());
            assertTrue(controls.toggle().bottom() < frame.toolbar().y());
            int previous = frame.board().x() - 1;
            for (var cell : List.of(controls.filter(), controls.previous(), controls.row(), controls.next(), controls.locate())) {
                assertTrue(cell.x() > previous);
                assertTrue(cell.y() >= fitted.board().bottom());
                assertTrue(cell.right() <= frame.board().right());
                assertTrue(cell.bottom() < frame.footer().y());
                previous = cell.right();
            }
        }
    }

    @Test
    void rowPriorityGlancesAtKnownBottlenecksAndHonorsBothFilters() {
        var reply = new Reply("line-1", true, List.of(), List.of(
                new EdgeView(1, 0, 1, List.of(), true, -1, "running", 1),
                new EdgeView(2, 0, 1, List.of(), true, -1, "empty", 0),
                new EdgeView(3, 0, 1, List.of(), true, -1, "lost", 0, FLUID, 0, 0),
                new EdgeView(4, 0, 1, List.of(), true, -1, "waiting", 0)),
                "ok", dev.autoui.logistics.dag.ExecutionProfile.DEFAULT, -1, -1, -1, Map.of(
                        1, new EdgeDiagnostic(FLOWING, 1, null), 2, new EdgeDiagnostic(STARVED, 0, null),
                        3, new EdgeDiagnostic(FAULTED, 0, null)));
        assertEquals(List.of(3, 2), DagXray.rows(reply, DagLayer.ALL, null));
        assertEquals(List.of(2), DagXray.rows(reply, DagLayer.ITEM, null));
        assertEquals(List.of(1), DagXray.rows(reply, DagLayer.ITEM, FLOWING));
        assertEquals(List.of(), DagXray.rows(reply, DagLayer.FLUID, STARVED));
    }

    @Test
    void measuredRatesUseSecondsOnlyForItems() {
        assertEquals("1.60", DagXray.rateNumber(ITEM, 8));
        assertEquals("10.00", DagXray.rateNumber(FLUID, 1000));
        assertEquals("40.96", DagXray.rateNumber(ENERGY, 4096));
    }

    @Test
    void bothCatalogsProvideEveryStateAndRateUnit() throws Exception {
        for (var language : List.of("en_us", "zh_cn")) {
            try (var input = new InputStreamReader(getClass().getResourceAsStream("/assets/autoui/lang/" + language + ".json"),
                    StandardCharsets.UTF_8)) {
                var keys = JsonParser.parseReader(input).getAsJsonObject();
                for (var state : EdgeDiagnostic.State.values()) {
                    var name = state.name().toLowerCase(Locale.ROOT);
                    assertFalse(keys.get("autoui.dag.xray.state." + name).getAsString().isBlank());
                    assertFalse(keys.get("autoui.dag.xray.short." + name).getAsString().isBlank());
                }
                for (var unit : List.of("item", "fluid", "energy")) {
                    assertTrue(keys.get("autoui.dag.xray.rate." + unit).getAsString().contains("%1$s"));
                }
            }
        }
    }
}
