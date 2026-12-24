package com.github.albertocavalcante.gvy.tools.sources;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/** Dependency-free build-tool controls: run identically under Gradle and Bazel. */
public final class SourceBundleGeneratorTest {
    private static final String COMPILE_STATIC = "groovy/transform/CompileStatic.class";
    private static final String IMMUTABLE = "groovy/transform/Immutable.class";
    private static final String MANIFEST = "META-INF/gvy/sources/groovy.properties";
    private static final String CLASS_INDEX = "META-INF/gvy/sources/groovy-class-digests.properties";

    private SourceBundleGeneratorTest() {}

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("gvy-source-bundle-test-");
        try {
            exercise(root);
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void exercise(Path root) throws Exception {
        Path binary = root.resolve("binary.jar");
        Path source = root.resolve("sources.jar");
        writeJar(binary, Map.of(COMPILE_STATIC, bytes("original compile class"), IMMUTABLE, bytes("original immutable class")));
        writeJar(source, Map.of(
                "groovy/transform/CompileStatic.java", bytes("package groovy.transform; public @interface CompileStatic {}"),
                "groovy/transform/Immutable.groovy", bytes("package groovy.transform; @interface Immutable {}"),
                "META-INF/LICENSE", bytes("original license"), "META-INF/NOTICE", bytes("original notice")));
        Path pins = root.resolve("pins.properties");
        Files.writeString(pins, "group=org.apache.groovy\nmodule=groovy\nversion=1\nbinarySha256=" + digest(binary)
                + "\nsourceSha256=" + digest(source) + "\n");
        Path resources = root.resolve("resources.jar");
        SourceBundleGenerator.main(new String[] {binary.toString(), source.toString(), pins.toString(), resources.toString()});
        Path repeated = root.resolve("repeat.jar");
        SourceBundleGenerator.main(new String[] {binary.toString(), source.toString(), pins.toString(), repeated.toString()});
        if (Files.mismatch(resources, repeated) != -1) throw new AssertionError("Source resource generation must be deterministic");

        Map<String, byte[]> packagedEntries = readJar(resources);
        packagedEntries.putAll(readJar(binary));
        Path packaged = root.resolve("packaged.jar");
        writeJar(packaged, packagedEntries);
        verify(packaged, binary, pins);

        Path malformed = root.resolve("malformed.jar");
        Files.writeString(malformed, "not a zip file");
        expectFailure("digest mismatch", () -> SourceBundleGenerator.main(
                new String[] {binary.toString(), malformed.toString(), pins.toString(), root.resolve("bad.jar").toString()}));

        packagedEntries.put(COMPILE_STATIC, bytes("changed shaded class"));
        writeJar(packaged, packagedEntries);
        expectFailure("differs from the source manifest", () -> verify(packaged, binary, pins));

        // Self-consistent packaged metadata cannot override the canonical expected component.
        packagedEntries.putAll(readJar(binary));
        packagedEntries.put(MANIFEST, new String(packagedEntries.get(MANIFEST), StandardCharsets.UTF_8)
                .replace("version=1", "version=2").getBytes(StandardCharsets.UTF_8));
        writeJar(packaged, packagedEntries);
        expectFailure("differs from canonical pins", () -> verify(packaged, binary, pins));

        packagedEntries.putAll(readJar(resources));
        packagedEntries.put(CLASS_INDEX, bytes(COMPILE_STATIC + "=fake-digest\n"));
        writeJar(packaged, packagedEntries);
        expectFailure("class index differs from pinned binary", () -> verify(packaged, binary, pins));
        System.out.println("Source bundle controls passed: deterministic, bad digest, changed class, substituted manifest, incomplete class index");
    }

    private static void verify(Path packaged, Path binary, Path pins) throws Exception {
        SourceBundleGenerator.main(new String[] {"--verify", packaged.toString(), binary.toString(), pins.toString()});
    }

    private static void expectFailure(String message, Operation operation) throws Exception {
        try {
            operation.run();
            throw new AssertionError("Expected failure: " + message);
        } catch (IOException expected) {
            if (!expected.getMessage().contains(message)) throw new AssertionError("Wrong failure: " + expected, expected);
        }
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static Map<String, byte[]> readJar(Path path) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (JarFile jar = new JarFile(path.toFile())) {
            var iterator = jar.entries();
            while (iterator.hasMoreElements()) {
                JarEntry entry = iterator.nextElement();
                if (!entry.isDirectory()) try (var input = jar.getInputStream(entry)) {
                    entries.put(entry.getName(), input.readAllBytes());
                }
            }
        }
        return entries;
    }

    private static void writeJar(Path path, Map<String, byte[]> entries) throws IOException {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
            for (var entry : new java.util.TreeMap<>(entries).entrySet()) {
                jar.putNextEntry(new JarEntry(entry.getKey()));
                jar.write(entry.getValue());
                jar.closeEntry();
            }
        }
    }

    private static String digest(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    @FunctionalInterface private interface Operation { void run() throws Exception; }
}
