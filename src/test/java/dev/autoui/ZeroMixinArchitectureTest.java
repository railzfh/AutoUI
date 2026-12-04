package dev.autoui;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZeroMixinArchitectureTest {
    // ADR-030: reviewed path -> SHA-256 of its normalized text. Any new injection needs a new ADR entry.
    private static final Map<String, String> AUDITED_MIXIN_FILES = Map.of();
    private static final Pattern HARD_OPTIONAL_API = Pattern.compile(
            "\\b(?:implementation|api|runtimeOnly|jarJar)\\s*[( ]\\s*['\"](?:mezz\\.jei:|maven\\.modrinth:jade:)");
    private static final String CONTAINER_LOCK_AT_PATH = "src/main/resources/META-INF/accesstransformer.cfg";
    private static final String CONTAINER_LOCK_RULE =
            "public net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey";
    private static final Pattern ACCESS_RULE = Pattern.compile(
            "(?:public|protected|default|private)(?:[+-]f)? (?:[\\w$]+[./])+[\\w$]+(?: \\S+)?");

    private static final Pattern TRANSFORM_API = Pattern.compile("""
            (?x) \\b (?:
                org[./]spongepowered[./](?:asm|mixin)
              | org[./]objectweb[./]asm
              | net[./](?:neoforged|minecraftforge)[./](?:accesstransformers?|coremods?)
              | cpw[./]mods[./]modlauncher[./](?:api[./](?:ITransformer|ITransformationService)
                  |serviceapi[./](?:ILaunchPluginService|ITransformerDiscoveryService))
              | net[./]neoforged[./]neoforgespi[./]coremod[./]ICoreMod
            ) \\b
            """);
    private static final Pattern SOURCE_FILE = Pattern.compile("\\.(?:java|groovy|kt)$");
    private static final Pattern PRIVATE_ACCESS = Pattern.compile(
            "\\b(?:ObfuscationReflectionHelper|getDeclared(?:Fields?|Methods?|Constructors?)|privateLookupIn|(?:tryS|s)etAccessible)\\b");
    private static final Pattern OPTIONAL_MOD_CLASS = Pattern.compile("(?<![\\w.])mekanism\\.(?:api|common)\\.");
    private static final Pattern MEKANISM_ARTIFACT = Pattern.compile("(?i)['\"][^'\"\\r\\n]*(?:mekanism[^'\"\\r\\n]*:[^'\"\\r\\n]+|:mekanism[^'\"\\r\\n]*|mekanism[^'\"\\r\\n]*\\.jar)['\"]");
    private static final Pattern TRANSFORM_PACKAGE = Pattern.compile("/(?:mixins?|asm|accesstransformers?|coremods?)/");
    private static final Pattern MIXIN_CONFIG = Pattern.compile("(?:mixins?(?:\\..+)?|.+\\.(?:mixins?|refmap))\\.json");
    private static final String MANIFEST_KEYS = "(?:MixinConfigs|MixinConnector|FMLAT|FMLCorePlugin)";
    private static final Pattern TRANSFORM_MANIFEST = Pattern.compile("(?mi)^" + MANIFEST_KEYS + ":");
    private static final String MOD_KEYS = "(?:mixins|accessTransformers|coreMods)";
    private static final Pattern TRANSFORM_MOD_METADATA = Pattern.compile(
            "(?m)^\\h*(?:\\[{1,2}\\h*['\"]?" + MOD_KEYS + "['\"]?\\h*\\]|['\"]?" + MOD_KEYS + "['\"]?\\h*=)");

    private static final String TRANSFORM_DEPENDENCY = """
            (?x: org\\.ow2\\.asm:[\\w.-]+ | org\\.spongepowered:(?:mixin|mixingradle)
               | net\\.fabricmc:sponge-mixin | io\\.github\\.llamalad7:mixinextras(?:-[\\w.-]+)?
               | net\\.(?:neoforged|minecraftforge):(?:accesstransformers|coremods)
               | net\\.neoforged\\.accesstransformers:[\\w.-]+)
            """.strip();
    private static final Pattern DEPENDENCY_COORDINATE = Pattern.compile("['\"]" + TRANSFORM_DEPENDENCY + "(?=[:'\"])");
    private static final Pattern DEPENDENCY_ID = Pattern.compile(TRANSFORM_DEPENDENCY);
    private static final String MAP_GROUP = "\\bgroup\\s*:\\s*['\"]([\\w.]+)['\"]";
    private static final String MAP_NAME = "\\bname\\s*:\\s*['\"]([\\w.-]+)['\"]";
    private static final String MAP_SEPARATOR = "(?:\\s*,\\s*\\w+\\s*:\\s*(?:['\"][^'\"]*['\"]|[\\w.$]+))*?\\s*,\\s*";
    private static final Pattern MAPPED_DEPENDENCY = Pattern.compile(
            MAP_GROUP + MAP_SEPARATOR + MAP_NAME + "|" + MAP_NAME + MAP_SEPARATOR + MAP_GROUP);
    private static final Pattern TRANSFORM_GRADLE = Pattern.compile(
            "['\"]org\\.spongepowered\\.mixin['\"]|\\b(?:mixins?\\s*\\{|accessTransformers?\\s*[.={(])|['\"]"
                    + MANIFEST_KEYS + "['\"]\\s*:");

    private static final String MULTILINE_LITERALS = "\"\"\"(?s:.*?)\"\"\"|'''(?s:.*?)'''";
    private static final Pattern TOML_MULTILINE_LITERAL = Pattern.compile(MULTILINE_LITERALS);
    private static final Pattern COMMENT_OR_LITERAL = Pattern.compile(MULTILINE_LITERALS
            + "|\"(?:\\\\.|[^\"\\\\])*+\"|'(?:\\\\.|[^'\\\\])*+'|//[^\\r\\n]*|/\\*(?s:.*?)\\*/");

    @Test
    void productionDoesNotDeclareBytecodeTransforms() throws IOException {
        var violations = findViolations(Path.of("."));
        assertTrue(violations.isEmpty(), () -> "Unapproved production Mixin, ASM, or access transformer usage:\n"
                + String.join("\n", violations));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("prohibitedDeclarations")
    void detectsProhibitedDeclarations(String path, String content, @TempDir Path project) throws IOException {
        initializeFixture(project);
        writeFixture(project, path, content);

        var violations = findViolations(project);
        assertEquals(1, violations.size(), () -> path + ": " + violations);
        assertTrue(violations.getFirst().startsWith(path + ": "), violations::toString);
    }

    private static Stream<Arguments> prohibitedDeclarations() {
        return Stream.of(
                Arguments.of("src/main/java/dev/autoui/client/DagScreen.java", "import mezz.jei.api.IModPlugin;"),
                Arguments.of("src/main/java/dev/autoui/client/RegistrarClient.java", "import snownee.jade.api.ITooltip;"),
                Arguments.of("src/main/resources/META-INF/neoforge.mods.toml", "[[dependencies.autoui]]\nmodId='jade'\ntype='required'"),
                Arguments.of("build.gradle", "dependencies { implementation 'mezz.jei:jei-1.21.1-neoforge-api:19.76.1.481' }"),
                Arguments.of("src/main/java/a/Read.java", "class Read { Object f = PatchedDataComponentMap.class.getDeclaredField(\"patch\"); }"),
                Arguments.of("src/main/java/a/Read.java", "class Read { Object l = MethodHandles.privateLookupIn(PatchedDataComponentMap.class, lookup); }"),
                Arguments.of("src/main/java/a/Read.java", "class Read { void load() { field.setAccessible(true); } }"),
                Arguments.of("src/main/java/a/Read.java", "class Read { boolean load() { return field.trySetAccessible(); } }"),
                Arguments.of("src/main/java/dev/autoui/compat/mekanism/Bridge.java", "import mekanism.api.chemical.ChemicalStack;"),
                Arguments.of("src/main/java/dev/autoui/compat/mekanism/Bridge.java",
                        "class Bridge { Object type = mekanism.api.chemical.ChemicalStack.class; }"),
                Arguments.of("src/main/java/a/Read.java", "class Read { String type = \"mekanism.api.chemical.IChemicalHandler\"; }"),
                Arguments.of("src/main/java/a/Read.java", "import net.neoforged.fml.util.ObfuscationReflectionHelper;"),
                Arguments.of("build.gradle", "plugins { id 'org.spongepowered.mixin' version '0.7-SNAPSHOT' }"),
                Arguments.of("build.gradle", "dependencies { implementation 'org.ow2.asm:asm:9.7' }"),
                Arguments.of("build.gradle", "dependencies { implementation 'mekanism:Mekanism:1.21.1-10.7.19.85' }"),
                Arguments.of("build.gradle", "dependencies { compileOnly group: 'mekanism', name: 'Mekanism', version: '10.7' }"),
                Arguments.of("src/main/resources/META-INF/neoforge.mods.toml",
                        "[[dependencies.autoui]]\ntype='required'\nmodId=\"mekanism\""),
                Arguments.of("src/main/resources/META-INF/neoforge.mods.toml",
                        "[[ 'dependencies' . \"autoui\" ]]\n\"modId\" = 'mekanism'\n\"type\" = 'required'"),
                Arguments.of("build.gradle", "dependencies { implementation('net.fabricmc:sponge-mixin:1') }"),
                Arguments.of("build.gradle", "dependencies { implementation group: 'org.ow2.asm', name: 'asm-tree' }"),
                Arguments.of("build.gradle", "dependencies { implementation name: 'at-parser', version: '13.0.1', "
                        + "group: 'net.neoforged.accesstransformers' }"),
                Arguments.of("build.gradle", "neoForge { accessTransformers.from('rules.cfg') }"),
                Arguments.of("build.gradle", "jar { manifest.attributes('MixinConfigs': 'patches.json') }"),
                Arguments.of("src/main/java/dev/autoui/mixin/InventoryPatch.java", "class InventoryPatch {}"),
                Arguments.of("src/main/java/dev/autoui/InventoryPatch.java",
                        "import org.spongepowered.asm.mixin.Mixin;\n@Mixin(Target.class) class InventoryPatch {}"),
                Arguments.of("src/main/java/dev/autoui/AsmPatch.java",
                        "class AsmPatch { org.objectweb.asm.ClassReader reader; }"),
                Arguments.of("src/main/java/dev/autoui/Access.java",
                        "import net.neoforged.accesstransformer.api.AccessTransformerEngine;"),
                Arguments.of("src/main/resources/META-INF/accesstransformer.cfg", "# No effective rule\n"),
                Arguments.of("src/main/resources/META-INF/accesstransformer.cfg",
                        "public-f net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey"),
                Arguments.of("src/main/resources/META-INF/accesstransformer.cfg",
                        "public net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey# comment"),
                Arguments.of("src/main/resources/META-INF/accesstransformer.cfg", """
                        public net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey
                        public example.Container otherField
                        """),
                Arguments.of("src/main/resources/META-INF/accesstransformer.cfg", """
                        public net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey
                        public net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey # duplicate
                        """),
                Arguments.of("src/main/resources/elsewhere/accesstransformer.cfg",
                        "public net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey"),
                Arguments.of("src/main/resources/META-INF/permissions.cfg",
                        "public net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey"),
                Arguments.of("src/main/resources/other.cfg", "protected example.Container field"),
                Arguments.of("src/main/resources/legacy_at.cfg", "public example.Container field"),
                Arguments.of("src/main/resources/autoui.mixins.json", "{}"),
                Arguments.of("src/main/resources/mixins.autoui.json", "{}"),
                Arguments.of("src/main/resources/autoui.refmap.json", "{}"),
                Arguments.of("src/main/resources/META-INF/coremods.json", "{\"patch\": \"transform.js\"}"),
                Arguments.of("src/main/resources/META-INF/neoforge.mods.toml",
                        "[[mixins]]\nconfig = \"patches.json\""),
                Arguments.of("src/main/templates/META-INF/neoforge.mods.toml", """
                        [[dependencies.${mod_id}]]
                        modId = "neoforge"
                        [[accessTransformers]]
                        file = "rules.cfg"
                        """),
                Arguments.of("src/main/resources/META-INF/MANIFEST.MF",
                        "Manifest-Version: 1.0\nFMLAT: rules.cfg\n"),
                Arguments.of("src/main/resources/META-INF/services/cpw.mods.modlauncher.api.ITransformationService",
                        "dev.autoui.LoaderIntegration\n"),
                Arguments.of("src/main/resources/META-INF/services/cpw.mods.modlauncher.serviceapi.ILaunchPluginService",
                        "dev.autoui.LaunchIntegration\n"),
                Arguments.of("src/main/resources/META-INF/services/cpw.mods.modlauncher.serviceapi.ITransformerDiscoveryService",
                        "dev.autoui.ServiceDiscovery\n"),
                Arguments.of("src/main/resources/META-INF/services/org.spongepowered.asm.mixin.connect.IMixinConnector",
                        "dev.autoui.LoaderIntegration\n"));
    }

    @Test
    void allowsTheSingleCanonicalRuleAndVanillaLockReads(@TempDir Path project) throws IOException {
        initializeFixture(project);
        writeFixture(project, "src/main/resources/META-INF/accesstransformer.cfg", """
                # Allow the lock probe to read the existing vanilla value.

                public\t  net.minecraft.world.level.block.entity.BaseContainerBlockEntity lockKey # only this field
                """);
        writeFixture(project, "src/main/java/dev/autoui/LockProbe.java", """
                import net.minecraft.world.LockCode;
                import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
                class LockProbe {
                    boolean isUnlocked(BaseContainerBlockEntity container) {
                        return LockCode.NO_LOCK.equals(container.lockKey);
                    }
                }
                """);

        assertEquals(List.of(), findViolations(project));
    }

    @Test
    void ignoresCommentsOrdinaryResourcesAndNonProductionCode(@TempDir Path project) throws IOException {
        initializeFixture(project);
        writeFixture(project, "build.gradle", """
                // id 'org.spongepowered.mixin'
                /* dependencies { implementation 'org.ow2.asm:asm:9.7' } */
                repositories { maven { url = 'https://repo.spongepowered.org/maven' } }
                dependencies { implementation group: 'org.spongepowered', name: 'configurate-core' }
                """);
        writeFixture(project, "src/main/java/dev/autoui/FastRender.java", """
                // import org.objectweb.asm.ClassReader;
                /** No org.spongepowered.asm.mixin.Mixin is needed. */
                class FastRender { String label = "SDF without Mixin or ASM"; }
                """);
        writeFixture(project, "src/main/java/dev/autoui/compat/mekanism/Bridge.java", """
                class Bridge { String handler = "mekanism.api.chemical.IChemicalHandler"; }
                """);
        writeFixture(project, "src/main/templates/META-INF/neoforge.mods.toml", """
                # [[accessTransformers]]
                description = '''
                [[mixins]]
                is not needed.
                '''
                [[dependencies.autoui]]
                "modId" = "mekanism"
                'type' = 'optional'
                """);
        writeFixture(project, "src/main/resources/assets/autoui/lang/en_us.json", """
                { "autoui.compat.mixin_status": "Zero Mixin, ASM or Access Transformer dependencies" }
                """);
        writeFixture(project, "src/main/resources/style.cfg", "public=false\n# protected example.Container field");
        writeFixture(project, "src/main/resources/META-INF/services/dev.autoui.Renderer", "dev.autoui.SdfRenderer\n");
        writeFixture(project, "src/test/java/dev/autoui/mixin/BytecodeTest.java", "import org.objectweb.asm.ClassReader;");
        var binary = project.resolve("src/main/resources/assets/autoui/font/test.ttf");
        Files.createDirectories(binary.getParent());
        Files.write(binary, new byte[] {(byte) 0xFF, (byte) 0xFE});

        assertEquals(List.of(), findViolations(project));
    }

    private static void initializeFixture(Path project) throws IOException {
        Files.createFile(project.resolve("build.gradle"));
        writeFixture(project, CONTAINER_LOCK_AT_PATH, CONTAINER_LOCK_RULE);
    }

    @Test
    void reportsMissingLockRule(@TempDir Path project) throws IOException {
        initializeFixture(project);
        Files.delete(project.resolve(CONTAINER_LOCK_AT_PATH));
        assertTrue(findViolations(project).stream().anyMatch(message -> message.startsWith(CONTAINER_LOCK_AT_PATH)));
    }

    private static void writeFixture(Path project, String path, String text) throws IOException {
        var file = project.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private static List<String> findViolations(Path project) throws IOException {
        var violations = new ArrayList<String>();
        if (!Files.isRegularFile(project.resolve(CONTAINER_LOCK_AT_PATH))) {
            violations.add(CONTAINER_LOCK_AT_PATH + ": missing audited container lock rule");
        }
        var build = withoutComments(Files.readString(project.resolve("build.gradle")));
        if (HARD_OPTIONAL_API.matcher(build).find()) violations.add("build.gradle: Jade and JEI APIs must be compileOnly");
        if (declaresGradleTransform(build)) {
            violations.add("build.gradle: bytecode transform dependency, plugin, or registration");
        }
        if (MEKANISM_ARTIFACT.matcher(build).find()
                || Pattern.compile("(?i)\\b(?:group|name)\\s*:\\s*['\"]mekanism['\"]").matcher(build).find()) {
            violations.add("build.gradle: Mekanism build dependency");
        }
        try (var files = Files.walk(project.resolve("src/main"))) {
            for (var file : files.filter(Files::isRegularFile).sorted().toList()) {
                var path = project.relativize(file).toString().replace('\\', '/');
                var violation = findProductionViolation(file, path);
                if (violation != null) violations.add(path + ": " + violation);
            }
        }
        return violations;
    }

    private static boolean auditedMixinFile(String path, Path file) throws IOException {
        var expected = AUDITED_MIXIN_FILES.get(path);
        if (expected == null) return false;
        try {
            var text = Files.readString(file).replace("\r\n", "\n");
            var hash = java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return expected.equals(HexFormat.of().formatHex(hash));
        } catch (java.security.NoSuchAlgorithmException missingSha256) {
            throw new AssertionError(missingSha256);
        }
    }

    private static boolean declaresGradleTransform(String script) {
        if (DEPENDENCY_COORDINATE.matcher(script).find() || TRANSFORM_GRADLE.matcher(script).find()) return true;
        var dependency = MAPPED_DEPENDENCY.matcher(script);
        while (dependency.find()) {
            var group = dependency.group(1) != null ? dependency.group(1) : dependency.group(4);
            var name = dependency.group(2) != null ? dependency.group(2) : dependency.group(3);
            if (DEPENDENCY_ID.matcher(group + ":" + name).matches()) return true;
        }
        return false;
    }

    private static String findProductionViolation(Path file, String path) throws IOException {
        var lowerPath = path.toLowerCase(Locale.ROOT);
        var name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (path.equals(CONTAINER_LOCK_AT_PATH)) {
            if (!accessRules(file).equals(List.of(CONTAINER_LOCK_RULE))) {
                return "only the single approved BaseContainerBlockEntity lockKey rule is permitted";
            }
        } else if (SOURCE_FILE.matcher(name).find()) {
            var code = withoutComments(Files.readString(file));
            if (PRIVATE_ACCESS.matcher(code).find()) return "private field access";
            if (code.contains("@Overwrite") || code.contains(".Overwrite") || code.contains("org.objectweb.asm"))
                return "forbidden overwrite or ASM";
            if ((TRANSFORM_PACKAGE.matcher(lowerPath).find() || TRANSFORM_API.matcher(code).find())
                    && !auditedMixinFile(path, file)) return "unaudited bytecode transform";
            if (code.contains("snownee.jade.") && !path.startsWith("src/main/java/dev/autoui/compat/jade/"))
                return "Jade type outside optional plugin";
            if (code.contains("mezz.jei.") && !path.startsWith("src/main/java/dev/autoui/compat/jei/"))
                return "JEI type outside optional plugin";
            if (OPTIONAL_MOD_CLASS.matcher(code).find()) {
                if (!path.startsWith("src/main/java/dev/autoui/compat/mekanism/")) return "Mekanism type outside optional bridge";
                if (OPTIONAL_MOD_CLASS.matcher(COMMENT_OR_LITERAL.matcher(code).replaceAll(" ")).find())
                    return "compile-time Mekanism linkage";
            }
        } else if (name.equals("accesstransformer.cfg") || name.endsWith("_at.cfg") || name.endsWith(".at.cfg")) {
            return "access transformer configuration";
        } else if (name.endsWith(".cfg") && accessRules(file).stream().anyMatch(ACCESS_RULE.asMatchPredicate())) {
            return "access transformer rule outside the approved location";
        } else if (MIXIN_CONFIG.matcher(name).matches()) {
            if (!auditedMixinFile(path, file)) return "unaudited Mixin configuration or refmap";
        } else if (lowerPath.endsWith("/meta-inf/coremods.json")) {
            return "coremod configuration";
        } else if (lowerPath.contains("/meta-inf/services/")) {
            if (TRANSFORM_API.matcher(file.getFileName().toString()).find()) return "bytecode transform service";
        } else if (lowerPath.endsWith("/meta-inf/manifest.mf")) {
            if (TRANSFORM_MANIFEST.matcher(Files.readString(file)).find()) return "bytecode transform manifest entry";
        } else if (name.matches("(?:neoforge\\.)?mods\\.toml(?:\\.template)?")) {
            // Match loader keys without requiring placeholders in metadata templates to be expanded.
            var metadata = TOML_MULTILINE_LITERAL.matcher(Files.readString(file)).replaceAll(" ");
            if (TRANSFORM_MOD_METADATA.matcher(metadata).find()
                    && (!auditedMixinFile(path, file) || metadata.contains("accessTransformers") || metadata.contains("coreMods")))
                return "unaudited bytecode transform mod metadata";
            var parsed = new TomlParser().parse(Files.readString(file).replace("${mod_id}", "autoui"));
            if (parsed.get("dependencies") instanceof UnmodifiableConfig dependencies) {
                for (var group : dependencies.entrySet()) {
                    if (!(group.getValue() instanceof List<?> entries)) continue;
                    for (var entry : entries) {
                        if (entry instanceof UnmodifiableConfig dep
                                && List.of("mekanism", "jade", "jei").contains(String.valueOf((Object) dep.get("modId")))
                                && !"optional".equals(dep.get("type"))) return "integration dependency must be optional";
                    }
                }
            }
        }
        return null;
    }

    private static List<String> accessRules(Path file) throws IOException {
        return Files.readAllLines(file).stream()
                // A '#' adjacent to a token can change what NeoForge parses as the rule.
                .map(line -> line.replaceFirst("(^|\\p{javaWhitespace})#.*", "").strip())
                .filter(line -> !line.isEmpty())
                .map(line -> line.replaceAll("\\p{javaWhitespace}+", " "))
                .toList();
    }

    private static String withoutComments(String source) {
        return COMMENT_OR_LITERAL.matcher(source).replaceAll(match -> match.group().startsWith("/")
                ? " " : Matcher.quoteReplacement(match.group()));
    }
}
