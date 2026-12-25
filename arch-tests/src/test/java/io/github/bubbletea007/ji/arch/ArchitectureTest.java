package io.github.bubbletea007.ji.arch;

import java.net.URI;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.domain.JavaAnnotation;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaGenericArrayType;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.JavaParameterizedType;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.domain.JavaTypeVariable;
import com.tngtech.archunit.core.domain.JavaWildcardType;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Enforces single-dependency core purity, 8-implementation-module star topology + zero-split-package ownership,
 * strict cycle-free 4-package core DAG ({@code ji.ai -> ji.core -> {ji.session, ji.middleware}}),
 * zero third-party API leakage (including inherited members, generics, type bounds, generic arrays,
 * throws, and annotations), and strict optional-addon isolation.
 */
class ArchitectureTest {
    private static final String BASE = "io.github.bubbletea007.ji.";
    private static final String ALL_JI = "io.github.bubbletea007.ji..";

    private static final Map<String, String> PACKAGE_OWNERSHIP = Map.ofEntries(
            Map.entry(BASE + "ai", "ji-agent-core"),
            Map.entry(BASE + "core", "ji-agent-core"),
            Map.entry(BASE + "session", "ji-agent-core"),
            Map.entry(BASE + "middleware", "ji-agent-core"),
            Map.entry(BASE + "workspace", "ji-workspace"),
            Map.entry(BASE + "skills", "ji-skills"),
            Map.entry(BASE + "mcp", "ji-mcp"),
            Map.entry(BASE + "codemode", "ji-codemode"),
            Map.entry(BASE + "acp", "ji-acp"),
            Map.entry(BASE + "eval", "ji-eval"),
            Map.entry(BASE + "spring", "ji-spring-boot-starter"));

    private static final List<String> OPTIONAL_ADDON_PACKAGES = List.of(
            BASE + "workspace..",
            BASE + "skills..",
            BASE + "codemode..",
            BASE + "mcp..",
            BASE + "acp..",
            BASE + "eval..");

    private static final Set<String> BANNED_CORE_JDK_CLASSES = Set.of(
            "java.io.File",
            "java.io.FileInputStream",
            "java.io.FileOutputStream",
            "java.io.FileReader",
            "java.io.FileWriter",
            "java.io.RandomAccessFile",
            "java.io.FileDescriptor",
            "java.util.zip.ZipFile",
            "java.util.jar.JarFile",
            "java.lang.ProcessBuilder",
            "java.lang.Process",
            "java.lang.ProcessHandle",
            "java.lang.Runtime");

    private static final List<String> FORBIDDEN_API_PREFIXES = List.of(
            "io.modelcontextprotocol.", "org.graalvm.", "org.snakeyaml.", "tools.jackson.", "com.fasterxml.jackson.");

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("io.github.bubbletea007.ji");
    }

    @Test
    void exactModulePackageOwnershipAndZeroSplitPackages() {
        Map<String, Set<String>> packageToRoots = new LinkedHashMap<>();
        Map<String, String> observedOwnership = new LinkedHashMap<>();
        for (JavaClass clazz : classes) {
            String pkg = clazz.getPackageName();
            if (!pkg.startsWith(BASE)) continue;
            URI source = clazz.getSource()
                    .map(s -> s.getUri())
                    .orElseThrow(() -> new AssertionError("Missing source URI for " + clazz.getName()));
            SourceRoot root = sourceRoot(source, pkg);
            packageToRoots.computeIfAbsent(pkg, ignored -> new HashSet<>()).add(root.key());
            observedOwnership.put(pkg, root.module());
        }
        packageToRoots.forEach((pkg, roots) ->
                assertEquals(1, roots.size(), () -> "Split package '" + pkg + "' is provided by " + roots));
        assertEquals(PACKAGE_OWNERSHIP, observedOwnership, "Unexpected package-to-module ownership");
        assertTrue(!packageToRoots.isEmpty(), "No project packages were scanned");
    }

    @Test
    void allTopLevelPackagesAreStrictlyFreeOfCycles() {
        slices().matching(BASE + "(*)..").should().beFreeOfCycles().check(classes);
    }

    @Test
    void noInternalPackageExistsInSdk() {
        noClasses()
                .that()
                .resideInAPackage(ALL_JI)
                .should()
                .resideInAPackage("..internal..")
                .check(classes);
    }

    @Test
    void springIsOnlyAllowedInSpringBootStarter() {
        noClasses()
                .that()
                .resideOutsideOfPackage(BASE + "spring..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("org.springframework..")
                .check(classes);
    }

    @Test
    void jiAutoConfigurationAndPropertiesNeverImportOptionalAddons() {
        String[] forbidden = {
            BASE + "workspace..",
            BASE + "skills..",
            BASE + "codemode..",
            BASE + "mcp..",
            BASE + "acp..",
            BASE + "eval..",
            "io.modelcontextprotocol..",
            "org.graalvm..",
            "org.snakeyaml.."
        };
        noClasses()
                .that()
                .haveNameMatching(
                        "io\\.github\\.bubbletea007\\.ji\\.spring\\.(JiAutoConfiguration|JiProperties)(\\$.*)?")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(forbidden)
                .check(classes);
    }

    @Test
    void zeroThirdPartyAiSdksOkHttpKotlinJackson2OrJunitInMainSources() {
        noClasses()
                .that()
                .resideInAPackage(ALL_JI)
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.openai..",
                        "com.anthropic..",
                        "com.google.genai..",
                        "dev.langchain4j..",
                        "org.springframework.ai..",
                        "okhttp3..",
                        "kotlin..",
                        "com.networknt..",
                        "com.fasterxml.jackson.databind..",
                        "com.fasterxml.jackson.core..",
                        "com.fasterxml.jackson.datatype..",
                        "com.fasterxml.jackson.dataformat..",
                        "com.fasterxml.jackson.module..",
                        "org.junit..")
                .check(classes);
    }

    @Test
    void jiAgentCoreHasNoFilesystemProcessMcpYamlGraalSpringOrSlf4jDependencies() {
        String[] corePackages = {BASE + "ai..", BASE + "core..", BASE + "session", BASE + "middleware.."};
        noClasses()
                .that()
                .resideInAnyPackage(corePackages)
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "java.nio.file..",
                        "org.slf4j..",
                        "org.graalvm..",
                        "org.snakeyaml..",
                        "io.modelcontextprotocol..",
                        BASE + "workspace..",
                        BASE + "skills..",
                        BASE + "mcp..",
                        BASE + "codemode..",
                        BASE + "acp..",
                        BASE + "eval..",
                        BASE + "spring..")
                .check(classes);

        noClasses()
                .that()
                .resideInAnyPackage(corePackages)
                .should()
                .dependOnClassesThat()
                .haveNameMatching(String.join("|", BANNED_CORE_JDK_CLASSES).replace(".", "\\."))
                .check(classes);
    }

    @Test
    void acyclicCoreDagAiToCoreToSessionAndMiddleware() {
        noClasses()
                .that()
                .resideInAPackage(BASE + "ai..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(BASE + "core..", BASE + "session", BASE + "middleware..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage(BASE + "core..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(BASE + "session", BASE + "middleware..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage(BASE + "middleware..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage(BASE + "session")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage(BASE + "session")
                .should()
                .dependOnClassesThat()
                .resideInAPackage(BASE + "middleware..")
                .check(classes);
    }

    @Test
    void optionalAddonsFormStrictStarTopologyOverCoreOnly() {
        for (String addon : OPTIONAL_ADDON_PACKAGES) {
            List<String> forbidden = new java.util.ArrayList<>();
            for (String peer : OPTIONAL_ADDON_PACKAGES) {
                if (!peer.equals(addon)) forbidden.add(peer);
            }
            forbidden.add(BASE + "spring..");
            if (!addon.equals(BASE + "mcp..")) {
                forbidden.add("io.modelcontextprotocol..");
                forbidden.add("org.slf4j..");
            }
            if (!addon.equals(BASE + "codemode..")) forbidden.add("org.graalvm..");
            if (!addon.equals(BASE + "skills..")) forbidden.add("org.snakeyaml..");

            noClasses()
                    .that()
                    .resideInAPackage(addon)
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage(forbidden.toArray(String[]::new))
                    .check(classes);
        }
    }

    @Test
    void noDesktopEmbeddedHttpServerOrConsolePrintingInSdk() {
        noClasses()
                .that()
                .resideInAPackage(ALL_JI)
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("java.awt..", "com.sun.net.httpserver..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage(ALL_JI)
                .and()
                .resideOutsideOfPackage(BASE + "examples..")
                .should()
                .accessField(System.class, "out")
                .orShould()
                .accessField(System.class, "err")
                .check(classes);
    }

    @Test
    void jacksonIsIsolatedToAiAndMcpAdapters() {
        noClasses()
                .that()
                .resideOutsideOfPackages(BASE + "ai..", BASE + "mcp..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("tools.jackson..", "com.fasterxml.jackson.annotation..")
                .check(classes);
    }

    @Test
    void reflectionAndToolAnnotationsAreConfinedToOptInUserBindingAdapters() {
        noClasses()
                .that()
                .resideInAPackage(ALL_JI)
                .and()
                .resideOutsideOfPackage(BASE + "spring..")
                .and()
                .haveNameNotMatching(
                        "io\\.github\\.bubbletea007\\.ji\\.(ai\\.(Schema|SchemaDeriver|TypeToken|JsonCodec)|core\\.AgentTools)(\\$.*)?")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("java.lang.reflect..")
                .check(classes);

        noClasses()
                .that()
                .resideInAnyPackage(OPTIONAL_ADDON_PACKAGES.toArray(String[]::new))
                .should()
                .dependOnClassesThat()
                .haveNameMatching("io\\.github\\.bubbletea007\\.ji\\.core\\.(AgentTools|Tool)")
                .check(classes);
    }

    @Test
    void publicConcreteClassesOutsideSpringAreFinal() {
        classes()
                .that()
                .resideInAPackage(ALL_JI)
                .and()
                .resideOutsideOfPackages(BASE + "spring..", BASE + "examples..")
                .and()
                .arePublic()
                .and()
                .areNotInterfaces()
                .and()
                .areNotEnums()
                .and()
                .areNotRecords()
                .and()
                .doNotHaveModifier(JavaModifier.ABSTRACT)
                .should()
                .haveModifier(JavaModifier.FINAL)
                .check(classes);
    }

    @Test
    void publicApiDoesNotLeakThirdPartySdksJacksonOrYaml() {
        ArchCondition<JavaClass> cleanPublicApi =
                new ArchCondition<>("not expose third-party SDK, YAML, or Jackson types in public API") {
                    @Override
                    public void check(JavaClass clazz, ConditionEvents events) {
                        checkAnnotations(clazz, "class " + clazz.getFullName(), clazz.getAnnotations(), events);
                        for (JavaTypeVariable<?> tv : clazz.getTypeParameters()) {
                            checkJavaType(
                                    clazz, "class " + clazz.getFullName() + " type param", tv, events, new HashSet<>());
                        }
                        clazz.getSuperclass()
                                .ifPresent(s -> checkJavaType(
                                        clazz,
                                        "class " + clazz.getFullName() + " superclass",
                                        s,
                                        events,
                                        new HashSet<>()));
                        for (JavaType iface : clazz.getInterfaces()) {
                            checkJavaType(
                                    clazz,
                                    "class " + clazz.getFullName() + " interface",
                                    iface,
                                    events,
                                    new HashSet<>());
                        }
                        boolean checkProtected = !clazz.getModifiers().contains(JavaModifier.FINAL);
                        for (JavaMethod m : clazz.getAllMethods()) {
                            if (m.getOwner().getFullName().equals(Object.class.getName())) continue;
                            if (!isVisible(m.getModifiers(), checkProtected)
                                    || m.getModifiers().contains(JavaModifier.SYNTHETIC)
                                    || m.getModifiers().contains(JavaModifier.BRIDGE)) continue;
                            String site = "method " + clazz.getFullName() + "#" + m.getName();
                            checkAnnotations(clazz, site, m.getAnnotations(), events);
                            for (JavaTypeVariable<?> tv : m.getTypeParameters()) {
                                checkJavaType(clazz, site + " type param", tv, events, new HashSet<>());
                            }
                            checkJavaType(clazz, site + " return", m.getReturnType(), events, new HashSet<>());
                            for (JavaType p : m.getParameterTypes()) {
                                checkJavaType(clazz, site + " param", p, events, new HashSet<>());
                            }
                            for (JavaClass ex : m.getExceptionTypes()) {
                                checkJavaType(clazz, site + " throws", ex, events, new HashSet<>());
                            }
                            m.getParameters()
                                    .forEach(p -> checkAnnotations(clazz, site + " param", p.getAnnotations(), events));
                        }
                        for (JavaConstructor ctor : clazz.getConstructors()) {
                            if (!isVisible(ctor.getModifiers(), checkProtected)
                                    || ctor.getModifiers().contains(JavaModifier.SYNTHETIC)) continue;
                            String site = "constructor " + ctor.getFullName();
                            checkAnnotations(clazz, site, ctor.getAnnotations(), events);
                            for (JavaTypeVariable<?> tv : ctor.getTypeParameters()) {
                                checkJavaType(clazz, site + " type param", tv, events, new HashSet<>());
                            }
                            for (JavaType p : ctor.getParameterTypes()) {
                                checkJavaType(clazz, site + " param", p, events, new HashSet<>());
                            }
                            for (JavaClass ex : ctor.getExceptionTypes()) {
                                checkJavaType(clazz, site + " throws", ex, events, new HashSet<>());
                            }
                            ctor.getParameters()
                                    .forEach(p -> checkAnnotations(clazz, site + " param", p.getAnnotations(), events));
                        }
                        for (JavaField f : clazz.getAllFields()) {
                            if (!isVisible(f.getModifiers(), checkProtected)
                                    || f.getModifiers().contains(JavaModifier.SYNTHETIC)) continue;
                            String site = "field " + clazz.getFullName() + "." + f.getName();
                            checkAnnotations(clazz, site, f.getAnnotations(), events);
                            checkJavaType(clazz, site, f.getType(), events, new HashSet<>());
                        }
                    }
                };

        classes()
                .that()
                .resideInAPackage(ALL_JI)
                .and()
                .arePublic()
                .should(cleanPublicApi)
                .check(classes);
    }

    @Test
    void noPublicMethodsAcceptOptionalParameters() {
        ArchCondition<JavaClass> noOptionalParams =
                new ArchCondition<>("not accept java.util.Optional parameters on public methods") {
                    @Override
                    public void check(JavaClass clazz, ConditionEvents events) {
                        for (JavaMethod m : clazz.getMethods()) {
                            if (!m.getModifiers().contains(JavaModifier.PUBLIC)
                                    || m.getModifiers().contains(JavaModifier.SYNTHETIC)
                                    || m.getModifiers().contains(JavaModifier.BRIDGE)) continue;
                            for (JavaType p : m.getParameterTypes()) {
                                if (java.util.Optional.class
                                        .getName()
                                        .equals(p.toErasure().getName())) {
                                    events.add(SimpleConditionEvent.violated(
                                            clazz,
                                            "public method "
                                                    + clazz.getFullName()
                                                    + "#"
                                                    + m.getName()
                                                    + " accepts java.util.Optional parameter"));
                                }
                            }
                        }
                    }
                };

        classes()
                .that()
                .resideInAPackage(ALL_JI)
                .and()
                .resideOutsideOfPackage(BASE + "examples..")
                .and()
                .arePublic()
                .should(noOptionalParams)
                .check(classes);
    }

    private static boolean isVisible(Set<JavaModifier> modifiers, boolean includeProtected) {
        return modifiers.contains(JavaModifier.PUBLIC)
                || (includeProtected && modifiers.contains(JavaModifier.PROTECTED));
    }

    private static void checkAnnotations(
            JavaClass owner, String site, Set<? extends JavaAnnotation<?>> annotations, ConditionEvents events) {
        for (var ann : annotations) {
            String rawName = ann.getRawType().getName();
            for (String prefix : FORBIDDEN_API_PREFIXES) {
                if (rawName.startsWith(prefix)) {
                    events.add(
                            SimpleConditionEvent.violated(owner, site + " exposes forbidden annotation @" + rawName));
                }
            }
        }
    }

    private static void checkJavaType(
            JavaClass owner, String site, JavaType type, ConditionEvents events, Set<JavaType> seen) {
        if (type == null || !seen.add(type)) return;
        JavaClass erasure = type.toErasure();
        JavaClass base = erasure.isArray() ? erasure.getBaseComponentType() : erasure;
        String rawName = base.getName();
        for (String prefix : FORBIDDEN_API_PREFIXES) {
            if (rawName.startsWith(prefix)) {
                events.add(SimpleConditionEvent.violated(owner, site + " exposes forbidden type " + rawName));
            }
        }
        if (type instanceof JavaParameterizedType pt) {
            for (JavaType arg : pt.getActualTypeArguments()) checkJavaType(owner, site, arg, events, seen);
        } else if (type instanceof JavaGenericArrayType gat) {
            checkJavaType(owner, site, gat.getComponentType(), events, seen);
        } else if (type instanceof JavaWildcardType wt) {
            for (JavaType b : wt.getUpperBounds()) checkJavaType(owner, site, b, events, seen);
            for (JavaType b : wt.getLowerBounds()) checkJavaType(owner, site, b, events, seen);
        } else if (type instanceof JavaTypeVariable<?> tv) {
            for (JavaType b : tv.getUpperBounds()) checkJavaType(owner, site, b, events, seen);
        }
    }

    private record SourceRoot(String key, String module) {}

    private static SourceRoot sourceRoot(URI source, String packageName) {
        String scheme = source.getScheme();
        if ("jar".equalsIgnoreCase(scheme)) {
            String specific = source.getSchemeSpecificPart();
            int separator = specific.indexOf("!/");
            String jarPart = separator >= 0 ? specific.substring(0, separator) : specific;
            Path jar = Path.of(URI.create(jarPart)).toAbsolutePath().normalize();
            return new SourceRoot(jar.toString(), moduleName(jar.getFileName().toString()));
        }
        if ("file".equalsIgnoreCase(scheme)) {
            Path classFile = Path.of(source);
            int packageDepth = packageName.isBlank() ? 0 : packageName.split("\\.").length;
            Path root = classFile;
            for (int i = 0; i < packageDepth + 1; i++) {
                root = root.getParent();
                if (root == null) throw new AssertionError("Cannot derive classpath root from " + source);
            }
            root = root.toAbsolutePath().normalize();
            Path moduleDir = root;
            if ("classes".equals(String.valueOf(root.getFileName()))) {
                moduleDir = root.getParent() == null ? root : root.getParent().getParent();
            } else if (moduleDir.getParent() != null) {
                moduleDir = moduleDir.getParent();
            }
            String mod = moduleDir == null
                    ? root.toString()
                    : moduleDir.getFileName().toString();
            return new SourceRoot(root.toString(), mod);
        }
        throw new AssertionError("Unsupported class source URI: " + source);
    }

    private static String moduleName(String fileName) {
        String name = fileName.endsWith(".jar") ? fileName.substring(0, fileName.length() - 4) : fileName;
        return name.replaceFirst("-\\d.*$", "");
    }
}
