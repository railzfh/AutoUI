package dev.autoui.logistics;

import dev.autoui.logistics.media.EnergyTransfer;
import dev.autoui.logistics.media.FluidTransfer;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogisticsModelArchitectureTest {
    @Test
    void networkDoesNotDeclareCoreLogisticsTypes() {
        var coreTypes = Set.of("Endpoint", "Availability", "Status");
        var nestedCoreTypes = Arrays.stream(LiveLineNetwork.class.getDeclaredClasses())
                .map(Class::getSimpleName).filter(coreTypes::contains).sorted().toList();
        assertEquals(List.of(), nestedCoreTypes, "Core logistics types belong in dev.autoui.logistics.model");
    }

    @Test
    void noParallelLineModelsOrSidecarExecutionServicesRemain() {
        var retired = List.of("DagLineService", "LineItemTransfer", "ItemTransfer", "dag.DagLegacyAdapter",
                "media.MediaLineSection", "media.MediaLinkService", "LiveLineNetwork$MediaRequest",
                "LiveLineData$Leg", "LiveLineNetwork$Route", "LiveLineNetwork$MemberDetails",
                "adapter.DeviceTelemetry", "filter.ItemFilter");
        for (var type : retired) {
            assertThrows(ClassNotFoundException.class, () ->
                    Class.forName("dev.autoui.logistics." + type, false, getClass().getClassLoader()), type);
        }
        assertEquals(List.of("dag"), Arrays.stream(LiveLineData.Line.class.getDeclaredFields())
                .filter(field -> field.getType() == DagLineState.class).map(field -> field.getName()).toList());
    }

    @Test
    void eachTransferKernelIsIndependent() throws IOException {
        assertIndependent(EnergyTransfer.class, FluidTransfer.class);
        assertIndependent(FluidTransfer.class, EnergyTransfer.class);
        assertIndependent(EnergyTransfer.class, DagItemExecution.class);
        assertIndependent(FluidTransfer.class, DagItemExecution.class);
        assertIndependent(DagItemExecution.class, FluidTransfer.class);
        assertIndependent(DagItemExecution.class, EnergyTransfer.class);
    }

    private static void assertIndependent(Class<?> transfer, Class<?> other) throws IOException {
        var forbidden = List.of(Type.getInternalName(other), Type.getInternalName(LiveLineNetwork.class));
        var violations = new TreeSet<String>();
        var path = "/" + Type.getInternalName(transfer) + ".class";
        try (var bytes = Objects.requireNonNull(transfer.getResourceAsStream(path), path)) {
            // A ClassWriter supplies visitors for method bodies as well as declarations.
            new ClassReader(bytes).accept(new ClassRemapper(new ClassWriter(0), new Remapper(Opcodes.ASM9) {
                @Override
                public String map(String name) {
                    if (forbidden.stream().anyMatch(type -> name.equals(type) || name.startsWith(type + "$"))) {
                        violations.add(name);
                    }
                    return name;
                }
            }), 0);
        }
        assertTrue(violations.isEmpty(), () -> transfer.getName() + " depends on " + violations);
        for (var member : transfer.getDeclaredClasses()) {
            assertIndependent(member, other);
        }
    }
}
