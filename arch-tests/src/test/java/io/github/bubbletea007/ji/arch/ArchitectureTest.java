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

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaField;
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
 * Enforces single-dependency core purity, 7-module zero-split-package topology, strict cycle-free
 * 4-package core DAG ({@code ji.ai -> ji.core -> {ji.session, ji.middleware}}), zero dependency
 * leakage (including arrays, generics, superclasses, throws, and annotations), and zero banned
 * runtime APIs across {@code ji-agent}.
 */
class ArchitectureTest {
    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("io.github.bubbletea007.ji");
    }

    @Test
    void noSplitPackagesAcrossPublishedModules() {
        Map<String, Set<String>> packageToRoots = new LinkedHashMap<>();
        Set<String> modules = new HashSet<>();
        for (JavaClass clazz : classes) {
            String packageName = clazz.getPackageName();
            if (!packageName.startsWith("io.github.bubbletea007.ji")) continue;
            URI source = clazz.getSource()
                    .map(s -> s.getUri())
                    .orElseThrow(() -> new AssertionError("Missing source URI for " + clazz.getName()));
            SourceRoot root = sourceRoot(source, packageName);
            packageToRoots
                    .computeIfAbsent(packageName, ignored -> new HashSet<>())
                    .add(root.key());
            modules.add(root.module());
        }
        packageToRoots.forEach((packageName, roots) ->
                assertEquals(1, roots.size(), () -> "Split package '" + packageName + "' is provided by " + roots));
        assertEquals(
                Set.of(
                        "ji-agent-core",
                        "ji-agent",
                        "ji-codemode",
                        "ji-mcp",
                        "ji-acp",
                        "ji-eval",
                        "ji-spring-boot-starter"),
                modules,
                "Expected exactly the seven published module roots, found: " + modules);
        assertTrue(packageToRoots.size() > 0, "No project packages were scanned");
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
            String moduleName = moduleDir == null
                    ? root.toString()
                    : moduleDir.getFileName().toString();
            return new SourceRoot(root.toString(), moduleName);
        }
        throw new AssertionError("Unsupported class source URI: " + source);
    }

    private static String moduleName(String fileName) {
        String name = fileName.endsWith(".jar") ? fileName.substring(0, fileName.length() - 4) : fileName;
        return name.replaceFirst("-\\d.*$", "");
    }

    @Test
    void allTopLevelPackagesAreStrictlyFreeOfCycles() {
        slices().matching("io.github.bubbletea007.ji.(*)..")
                .should()
                .beFreeOfCycles()
                .check(classes);
    }

    @Test
    void noInternalPackageExistsInSdk() {
        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji..")
                .should()
                .resideInAPackage("..internal..")
                .check(classes);
    }

    @Test
    void springIsOnlyAllowedInSpringBootStarter() {
        noClasses()
                .that()
                .resideOutsideOfPackage("io.github.bubbletea007.ji.spring..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("org.springframework..")
                .check(classes);
    }

    @Test
    void jiAutoConfigurationNeverImportsOptionalAddons() {
        noClasses()
                .that()
                .haveNameMatching("io\\.github\\.bubbletea007\\.ji\\.spring\\.JiAutoConfiguration(\\$.*)?")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.agent..",
                        "io.github.bubbletea007.ji.codemode..",
                        "io.github.bubbletea007.ji.mcp..",
                        "io.modelcontextprotocol..",
                        "org.graalvm..")
                .check(classes);
    }

    @Test
    void zeroThirdPartyAiSdksOkHttpKotlinJackson2OrSchemaValidatorLibrariesAnywhere() {
        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "com.openai..",
                        "com.anthropic..",
                        "okhttp3..",
                        "kotlin..",
                        "com.networknt..",
                        "com.fasterxml.jackson.databind..",
                        "com.fasterxml.jackson.core..",
                        "com.fasterxml.jackson.datatype..")
                .check(classes);
    }

    @Test
    void jiAgentCoreHasNoFilesystemProcessMcpSpringOrSlf4jDependencies() {
        noClasses()
                .that()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.ai..",
                        "io.github.bubbletea007.ji.core..",
                        "io.github.bubbletea007.ji.session..",
                        "io.github.bubbletea007.ji.middleware..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "java.nio.file..",
                        "org.slf4j..",
                        "org.graalvm..",
                        "io.modelcontextprotocol..",
                        "io.github.bubbletea007.ji.mcp..",
                        "io.github.bubbletea007.ji.agent..",
                        "io.github.bubbletea007.ji.codemode..",
                        "io.github.bubbletea007.ji.acp..",
                        "io.github.bubbletea007.ji.eval..",
                        "io.github.bubbletea007.ji.spring..")
                .check(classes);

        noClasses()
                .that()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.ai..",
                        "io.github.bubbletea007.ji.core..",
                        "io.github.bubbletea007.ji.session..",
                        "io.github.bubbletea007.ji.middleware..")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.io.File")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.io.FileInputStream")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.io.FileOutputStream")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.io.FileReader")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.io.FileWriter")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.io.RandomAccessFile")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.io.FileDescriptor")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.lang.ProcessBuilder")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.lang.Process")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.lang.ProcessHandle")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("java.lang.Runtime")
                .check(classes);
    }

    @Test
    void acyclicCoreDagAiToCoreToSessionAndMiddleware() {
        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.ai..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.core..",
                        "io.github.bubbletea007.ji.session..",
                        "io.github.bubbletea007.ji.middleware..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.core..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("io.github.bubbletea007.ji.session..", "io.github.bubbletea007.ji.middleware..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.middleware..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("io.github.bubbletea007.ji.session..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.session..")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("io.github.bubbletea007.ji.middleware..")
                .check(classes);
    }

    @Test
    void optionalAddonsAreMutuallyIndependent() {
        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.mcp..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.agent..",
                        "io.github.bubbletea007.ji.codemode..",
                        "io.github.bubbletea007.ji.acp..",
                        "io.github.bubbletea007.ji.eval..",
                        "io.github.bubbletea007.ji.spring..",
                        "org.graalvm..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.agent..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.codemode..",
                        "io.github.bubbletea007.ji.mcp..",
                        "io.modelcontextprotocol..",
                        "io.github.bubbletea007.ji.acp..",
                        "io.github.bubbletea007.ji.eval..",
                        "io.github.bubbletea007.ji.spring..",
                        "org.graalvm..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.codemode..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.agent..",
                        "io.github.bubbletea007.ji.mcp..",
                        "io.modelcontextprotocol..",
                        "io.github.bubbletea007.ji.acp..",
                        "io.github.bubbletea007.ji.eval..",
                        "io.github.bubbletea007.ji.spring..",
                        "org.slf4j..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.acp..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.agent..",
                        "io.github.bubbletea007.ji.codemode..",
                        "io.github.bubbletea007.ji.mcp..",
                        "io.modelcontextprotocol..",
                        "io.github.bubbletea007.ji.eval..",
                        "io.github.bubbletea007.ji.spring..",
                        "org.slf4j..",
                        "org.graalvm..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.eval..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.agent..",
                        "io.github.bubbletea007.ji.codemode..",
                        "io.github.bubbletea007.ji.mcp..",
                        "io.modelcontextprotocol..",
                        "io.github.bubbletea007.ji.acp..",
                        "io.github.bubbletea007.ji.spring..",
                        "org.slf4j..",
                        "org.junit..",
                        "org.graalvm..")
                .check(classes);
    }

    @Test
    void noDesktopEmbeddedHttpServerOrConsolePrintingInSdk() {
        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("java.awt..", "com.sun.net.httpserver..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji..")
                .and()
                .resideOutsideOfPackage("io.github.bubbletea007.ji.examples..")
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
                .resideOutsideOfPackages("io.github.bubbletea007.ji.ai..", "io.github.bubbletea007.ji.mcp..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("tools.jackson..", "com.fasterxml.jackson.annotation..")
                .check(classes);
    }

    @Test
    void reflectionIsConfinedToOptInUserBindingAdapters() {
        noClasses()
                .that()
                .resideInAnyPackage(
                        "io.github.bubbletea007.ji.ai..",
                        "io.github.bubbletea007.ji.core..",
                        "io.github.bubbletea007.ji.session..",
                        "io.github.bubbletea007.ji.middleware..",
                        "io.github.bubbletea007.ji.agent..",
                        "io.github.bubbletea007.ji.codemode..",
                        "io.github.bubbletea007.ji.mcp..",
                        "io.github.bubbletea007.ji.acp..",
                        "io.github.bubbletea007.ji.eval..")
                .and()
                .haveNameNotMatching(
                        "io\\.github\\.bubbletea007\\.ji\\.(ai\\.(Schema|SchemaDeriver|TypeToken|JsonCodec)|core\\.AgentTools)(\\$.*)?")
                .should()
                .dependOnClassesThat()
                .resideInAPackage("java.lang.reflect..")
                .check(classes);

        noClasses()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji.agent..")
                .should()
                .dependOnClassesThat()
                .haveFullyQualifiedName("io.github.bubbletea007.ji.core.AgentTools")
                .orShould()
                .dependOnClassesThat()
                .haveFullyQualifiedName("io.github.bubbletea007.ji.core.Tool")
                .check(classes);
    }

    @Test
    void publicConcreteClassesOutsideSpringAreFinal() {
        classes()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji..")
                .and()
                .resideOutsideOfPackages("io.github.bubbletea007.ji.spring..", "io.github.bubbletea007.ji.examples..")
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
    void publicApiDoesNotLeakThirdPartySdksOrJacksonIncludingArraysGenericsAndThrows() {
        List<String> forbiddenPrefixes =
                List.of("io.modelcontextprotocol.", "org.graalvm.", "tools.jackson.", "com.fasterxml.jackson.");

        ArchCondition<JavaClass> haveCleanPublicSignatures =
                new ArchCondition<>("not expose third-party SDK or Jackson types/annotations in public API") {
                    @Override
                    public void check(JavaClass clazz, ConditionEvents events) {
                        checkAnnotations(
                                clazz,
                                "class " + clazz.getFullName(),
                                clazz.getAnnotations(),
                                forbiddenPrefixes,
                                events);
                        clazz.getSuperclass()
                                .ifPresent(s -> checkJavaType(
                                        clazz,
                                        "class " + clazz.getFullName() + " superclass",
                                        s,
                                        forbiddenPrefixes,
                                        events,
                                        new HashSet<>()));
                        for (JavaType iface : clazz.getInterfaces()) {
                            checkJavaType(
                                    clazz,
                                    "class " + clazz.getFullName() + " interface",
                                    iface,
                                    forbiddenPrefixes,
                                    events,
                                    new HashSet<>());
                        }
                        boolean checkProtected = !clazz.getModifiers().contains(JavaModifier.FINAL);
                        for (JavaMethod method : clazz.getMethods()) {
                            boolean visible = method.getModifiers().contains(JavaModifier.PUBLIC)
                                    || (checkProtected && method.getModifiers().contains(JavaModifier.PROTECTED));
                            if (!visible
                                    || method.getModifiers().contains(JavaModifier.SYNTHETIC)
                                    || method.getModifiers().contains(JavaModifier.BRIDGE)) continue;
                            checkAnnotations(
                                    clazz,
                                    "method " + method.getFullName(),
                                    method.getAnnotations(),
                                    forbiddenPrefixes,
                                    events);
                            checkJavaType(
                                    clazz,
                                    "method " + method.getFullName() + " return type",
                                    method.getReturnType(),
                                    forbiddenPrefixes,
                                    events,
                                    new HashSet<>());
                            for (JavaType param : method.getParameterTypes()) {
                                checkJavaType(
                                        clazz,
                                        "method " + method.getFullName() + " parameter",
                                        param,
                                        forbiddenPrefixes,
                                        events,
                                        new HashSet<>());
                            }
                            for (JavaClass thrown : method.getExceptionTypes()) {
                                checkJavaType(
                                        clazz,
                                        "method " + method.getFullName() + " throws",
                                        thrown,
                                        forbiddenPrefixes,
                                        events,
                                        new HashSet<>());
                            }
                            method.getParameters()
                                    .forEach(p -> checkAnnotations(
                                            clazz,
                                            "method " + method.getFullName() + " parameter",
                                            p.getAnnotations(),
                                            forbiddenPrefixes,
                                            events));
                        }
                        for (JavaConstructor ctor : clazz.getConstructors()) {
                            boolean visible = ctor.getModifiers().contains(JavaModifier.PUBLIC)
                                    || (checkProtected && ctor.getModifiers().contains(JavaModifier.PROTECTED));
                            if (!visible || ctor.getModifiers().contains(JavaModifier.SYNTHETIC)) continue;
                            checkAnnotations(
                                    clazz,
                                    "constructor " + ctor.getFullName(),
                                    ctor.getAnnotations(),
                                    forbiddenPrefixes,
                                    events);
                            for (JavaType param : ctor.getParameterTypes()) {
                                checkJavaType(
                                        clazz,
                                        "constructor " + ctor.getFullName() + " parameter",
                                        param,
                                        forbiddenPrefixes,
                                        events,
                                        new HashSet<>());
                            }
                            for (JavaClass thrown : ctor.getExceptionTypes()) {
                                checkJavaType(
                                        clazz,
                                        "constructor " + ctor.getFullName() + " throws",
                                        thrown,
                                        forbiddenPrefixes,
                                        events,
                                        new HashSet<>());
                            }
                            ctor.getParameters()
                                    .forEach(p -> checkAnnotations(
                                            clazz,
                                            "constructor " + ctor.getFullName() + " parameter",
                                            p.getAnnotations(),
                                            forbiddenPrefixes,
                                            events));
                        }
                        for (JavaField field : clazz.getFields()) {
                            boolean visible = field.getModifiers().contains(JavaModifier.PUBLIC)
                                    || (checkProtected && field.getModifiers().contains(JavaModifier.PROTECTED));
                            if (!visible || field.getModifiers().contains(JavaModifier.SYNTHETIC)) continue;
                            checkAnnotations(
                                    clazz,
                                    "field " + field.getFullName(),
                                    field.getAnnotations(),
                                    forbiddenPrefixes,
                                    events);
                            checkJavaType(
                                    clazz,
                                    "field " + field.getFullName(),
                                    field.getType(),
                                    forbiddenPrefixes,
                                    events,
                                    new HashSet<>());
                        }
                    }
                };

        classes()
                .that()
                .resideInAPackage("io.github.bubbletea007.ji..")
                .and()
                .arePublic()
                .should(haveCleanPublicSignatures)
                .check(classes);
    }

    private static void checkAnnotations(
            JavaClass owner,
            String site,
            Set<? extends com.tngtech.archunit.core.domain.JavaAnnotation<?>> annotations,
            List<String> forbiddenPrefixes,
            ConditionEvents events) {
        for (var ann : annotations) {
            String rawName = ann.getRawType().getName();
            for (String prefix : forbiddenPrefixes) {
                if (rawName.startsWith(prefix)) {
                    events.add(
                            SimpleConditionEvent.violated(owner, site + " exposes forbidden annotation @" + rawName));
                }
            }
        }
    }

    private static void checkJavaType(
            JavaClass owner,
            String site,
            JavaType type,
            List<String> forbiddenPrefixes,
            ConditionEvents events,
            Set<JavaType> seen) {
        if (type == null || !seen.add(type)) return;
        JavaClass erasure = type.toErasure();
        JavaClass base = erasure.isArray() ? erasure.getBaseComponentType() : erasure;
        String rawName = base.getName();
        for (String prefix : forbiddenPrefixes) {
            if (rawName.startsWith(prefix)) {
                events.add(SimpleConditionEvent.violated(owner, site + " exposes forbidden type " + rawName));
            }
        }
        if (type instanceof JavaParameterizedType pt) {
            for (JavaType arg : pt.getActualTypeArguments()) {
                checkJavaType(owner, site, arg, forbiddenPrefixes, events, seen);
            }
        } else if (type instanceof JavaWildcardType wt) {
            for (JavaType b : wt.getUpperBounds()) checkJavaType(owner, site, b, forbiddenPrefixes, events, seen);
            for (JavaType b : wt.getLowerBounds()) checkJavaType(owner, site, b, forbiddenPrefixes, events, seen);
        } else if (type instanceof JavaTypeVariable<?> tv) {
            for (JavaType b : tv.getUpperBounds()) checkJavaType(owner, site, b, forbiddenPrefixes, events, seen);
        }
    }
}
