package com.github.albertocavalcante.gvy.tools.sources;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/** Standard-JDK resource generation shared by Gradle and Bazel; no runtime compiler or repository access. */
public final class SourceBundleGenerator {
    private static final String PREFIX = "META-INF/gvy/sources/";
    private static final String MANIFEST = PREFIX + "groovy.properties";
    private static final String CLASS_INDEX = PREFIX + "groovy-class-digests.properties";
    private static final String SOURCE_ARCHIVE = PREFIX + "groovy-sources.jar";
    private static final long MAX_ARCHIVE_BYTES = 64L * 1024 * 1024;
    private static final LocalDateTime ZIP_TIME = LocalDateTime.of(1980, 1, 1, 0, 0);

    private SourceBundleGenerator() {}

    public static void main(String[] args) throws Exception {
        if ((args.length == 4 || args.length == 5) && "--verify".equals(args[0])) {
            verify(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
            if (args.length == 5) Files.writeString(Path.of(args[4]), "Verified bundled Groovy source provenance\n");
            return;
        }
        if (args.length != 4) {
            throw new IllegalArgumentException("Expected binary JAR, source JAR, version/digest pins and output JAR");
        }
        generate(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
    }

    private static void generate(Path binary, Path sources, Path pins, Path output) throws Exception {
        Properties expected = readProperties(Files.newInputStream(pins));
        String binaryDigest = required(expected, "binarySha256");
        String sourceDigest = required(expected, "sourceSha256");
        requireDigest(binary, binaryDigest);
        requireDigest(sources, sourceDigest);

        TreeMap<String, String> classDigests = classDigests(binary);
        TreeMap<String, String> manifest = new TreeMap<>();
        for (String key : List.of("group", "module", "version")) {
            manifest.put(key, required(expected, key));
        }
        manifest.put("format", "1");
        manifest.put("binarySha256", binaryDigest);
        manifest.put("sourceSha256", sourceDigest);
        manifest.put("sourceResource", SOURCE_ARCHIVE);
        Files.createDirectories(output.toAbsolutePath().getParent());
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(output))) {
            writeEntry(jar, MANIFEST, propertiesBytes(manifest));
            writeEntry(jar, CLASS_INDEX, propertiesBytes(classDigests));
            JarEntry nested = entry(SOURCE_ARCHIVE);
            jar.putNextEntry(nested);
            try (InputStream input = Files.newInputStream(sources)) {
                input.transferTo(jar);
            }
            jar.closeEntry();
            try (JarFile sourceJar = new JarFile(sources.toFile())) {
                for (String notice : List.of("LICENSE", "NOTICE")) {
                    JarEntry original = sourceJar.getJarEntry("META-INF/" + notice);
                    if (original == null) throw new IOException("Bundled sources lack required license/notice");
                    try (InputStream input = sourceJar.getInputStream(original)) {
                        writeEntry(jar, PREFIX + notice + ".groovy", input.readAllBytes());
                    }
                }
            }
        }
    }

    private static TreeMap<String, String> classDigests(Path binary) throws Exception {
        TreeMap<String, String> classDigests = new TreeMap<>();
        try (JarFile jar = new JarFile(binary.toFile())) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (!entry.isDirectory() && entry.getName().endsWith(".class")) {
                    try (InputStream input = jar.getInputStream(entry)) {
                        if (classDigests.put(entry.getName(), sha256(input)) != null) {
                            throw new IOException("Duplicate class in bundled component");
                        }
                    }
                }
            }
        }
        if (!classDigests.containsKey("groovy/transform/CompileStatic.class")
                || !classDigests.containsKey("groovy/transform/Immutable.class")) {
            throw new IOException("Pinned component does not provide the required Groovy annotations");
        }

        return classDigests;
    }

    /** Verify the component bytes actually retained after shading, not just the inputs chosen before packaging. */
    private static void verify(Path packaged, Path binary, Path pins) throws Exception {
        Properties expected = readProperties(Files.newInputStream(pins));
        requireDigest(binary, required(expected, "binarySha256"));
        Map<String, String> expectedClasses = classDigests(binary);
        try (JarFile jar = new JarFile(packaged.toFile())) {
            Properties manifest = readProperties(jar.getInputStream(requiredEntry(jar, MANIFEST)));
            Properties classes = readProperties(jar.getInputStream(requiredEntry(jar, CLASS_INDEX)));
            for (String key : List.of("group", "module", "version", "binarySha256", "sourceSha256")) {
                if (!required(expected, key).equals(required(manifest, key))) {
                    throw new IOException("Packaged source manifest differs from canonical pins: " + key);
                }
            }
            if (!"1".equals(required(manifest, "format")) || !SOURCE_ARCHIVE.equals(required(manifest, "sourceResource"))) {
                throw new IOException("Unsupported packaged source manifest");
            }
            if (!classes.equals(expectedClasses)) throw new IOException("Packaged class index differs from pinned binary");
            String expectedSource = required(expected, "sourceSha256");
            try (InputStream source = jar.getInputStream(requiredEntry(jar, required(manifest, "sourceResource")))) {
                if (!sha256(source).equals(expectedSource)) throw new IOException("Packaged source digest mismatch");
            }
            for (String name : classes.stringPropertyNames()) {
                try (InputStream input = jar.getInputStream(requiredEntry(jar, name))) {
                    if (!sha256(input).equals(classes.getProperty(name))) {
                        throw new IOException("Packaged Groovy component differs from the source manifest: " + name);
                    }
                }
            }
        }
    }

    private static JarEntry requiredEntry(JarFile jar, String name) throws IOException {
        JarEntry entry = jar.getJarEntry(name);
        if (entry == null) throw new IOException("Required bundled resource is missing: " + name);
        return entry;
    }

    private static void requireDigest(Path file, String expected) throws Exception {
        if (!expected.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Expected pinned SHA-256");
        if (Files.size(file) > MAX_ARCHIVE_BYTES) throw new IOException("Bundled component exceeds size limit");
        try (InputStream input = Files.newInputStream(file)) {
            if (!sha256(input).equals(expected)) throw new IOException("Bundled component digest mismatch");
        }
    }

    private static String sha256(InputStream input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        int read;
        long total = 0;
        while ((read = input.read(buffer)) >= 0) {
            total += read;
            if (total > MAX_ARCHIVE_BYTES) throw new IOException("Bundled entry exceeds size limit");
            digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Properties readProperties(InputStream input) throws IOException {
        try (var reader = new java.io.InputStreamReader(input, StandardCharsets.UTF_8)) {
            Properties result = new Properties();
            result.load(reader);
            return result;
        }
    }

    private static String required(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing source manifest field: " + key);
        return value;
    }

    private static byte[] propertiesBytes(Map<String, String> values) {
        StringBuilder result = new StringBuilder();
        for (var entry : values.entrySet()) {
            result.append(escape(entry.getKey())).append('=').append(escape(entry.getValue())).append('\n');
        }
        return result.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("=", "\\=").replace(":", "\\:");
    }

    private static JarEntry entry(String name) {
        JarEntry result = new JarEntry(name);
        result.setTimeLocal(ZIP_TIME);
        return result;
    }

    private static void writeEntry(JarOutputStream jar, String name, byte[] bytes) throws IOException {
        jar.putNextEntry(entry(name));
        jar.write(bytes);
        jar.closeEntry();
    }
}
