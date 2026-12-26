package dev.elide.javac;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A declaration projection for Native Image. It carries class file data, never compiled code.
 * Embedded projections bind physical class entries, sorted by the Java String order of their
 * UTF-8 archive names. Sibling indexes bind the original archive byte for byte.
 */
public final class NativeDeclarations {
    private static final String PREFIX = "META-INF/rote/";
    private static final String HEADER = "{\"format\":\"rote-jvm-native-v1\",\"release\":\"" + Runtime.version().feature() + "\",\"artifact\":\"";
    private static final int MEMBER_LIMIT = 48 * 1024 * 1024;
    private static final int ARCHIVE_LIMIT = 128 * 1024 * 1024;
    private static final int ENTRY_LIMIT = 32768;
    private static final HexFormat HEX = HexFormat.of();

    private final StringBuilder declarations = new StringBuilder();
    private final MessageDigest digest = sha256();
    private final MessageDigest content = sha256();
    private int remaining = ARCHIVE_LIMIT;

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void quote(String value) {
        declarations.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                declarations.append('\\').append(c);
            } else if (c < 32 || c > 126) {
                declarations.append("\\u").append(HEX.toHexDigits(c));
            } else {
                declarations.append(c);
            }
        }
        declarations.append('"');
    }

    private void readClass(String name, long size, InputStream input) throws IOException {
        if (size < 1 || size > MEMBER_LIMIT || size > remaining) {
            throw new IOException("Invalid class file size");
        }
        remaining -= (int) size;
        byte[] bytes = input.readNBytes((int) size + 1);
        if (bytes.length != size) {
            throw new IOException("Class file changed during indexing");
        }
        byte[] hash = content.digest(bytes);
        digest.update(name.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(hash);
        if (name.equals("module-info.class") || name.startsWith("META-INF/")) {
            return;
        }
        var model = ClassFile.of().parse(bytes);
        String internal = model.thisClass().asInternalName();
        if (!name.equals(internal + ".class")) {
            throw new IOException("Unexpected class path " + name);
        }
        String binary = internal.replace('/', '.');
        int flags = model.flags().flagsMask();
        String kind = (flags & ClassFile.ACC_ANNOTATION) != 0 ? "annotation" :
                        (flags & ClassFile.ACC_INTERFACE) != 0 ? "interface" :
                        (flags & ClassFile.ACC_ENUM) != 0 ? "enum" :
                        model.findAttribute(Attributes.record()).isPresent() ? "record" : "class";
        if (!declarations.isEmpty()) {
            declarations.append(',');
        }
        quote(binary + "|" + kind);
        declarations.append(":{\"path\":");
        quote(binary);
        declarations.append(",\"kind\":");
        quote(kind);
        declarations.append(",\"sha256\":\"").append(HEX.formatHex(hash)).append("\",\"major\":").append(model.majorVersion());
        declarations.append(",\"flags\":").append(flags).append(",\"fields\":[");
        boolean comma = false;
        for (var field : model.fields()) {
            if (comma) {
                declarations.append(',');
            }
            quote(field.fieldName().stringValue() + ":" + field.fieldType().stringValue());
            comma = true;
        }
        declarations.append("],\"methods\":[");
        comma = false;
        for (var method : model.methods()) {
            if (comma) {
                declarations.append(',');
            }
            quote(method.methodName().stringValue() + method.methodType().stringValue());
            comma = true;
        }
        declarations.append("]}");
        if (declarations.length() > MEMBER_LIMIT - 256) {
            throw new IOException("Oversized declaration projection");
        }
    }

    private byte[] json(String artifact) {
        return (HEADER + artifact + "\",\"declarations\":{" + declarations + "}}\n").getBytes(StandardCharsets.UTF_8);
    }

    static void writeDirectory(Path root) throws IOException {
        // A version-specific -d must never grow its own META-INF/rote. A directory tree also
        // cannot tell us whether the final manifest will enable multi-release selection.
        for (Path ancestor = root; ancestor != null; ancestor = ancestor.getParent()) {
            if (ancestor.endsWith("META-INF/versions")) {
                return;
            }
        }
        if (Files.exists(root.resolve("META-INF/versions"), LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        var directory = root.resolve(PREFIX);
        if (Files.isSymbolicLink(directory.getParent()) || Files.isSymbolicLink(directory)) {
            return;
        }
        Path facts = directory.resolve("facts.json");
        Path binding = directory.resolve("artifact.sha256");
        if (Files.exists(facts, LinkOption.NOFOLLOW_LINKS) || Files.exists(binding, LinkOption.NOFOLLOW_LINKS)) {
            // Another processor or a copied dependency may already own these resources.
            if (!Files.isRegularFile(facts, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(binding, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            try (var in = Files.newInputStream(facts)) {
                if (!HEADER.equals(new String(in.readNBytes(HEADER.length()), StandardCharsets.US_ASCII))) {
                    return;
                }
            }
        }
        var classes = new TreeMap<String, Path>();
        try (var walk = Files.walk(root)) {
            var paths = walk.iterator();
            for (int count = 0; paths.hasNext(); count++) {
                Path file = paths.next();
                if (count > ENTRY_LIMIT || Files.isSymbolicLink(file)) {
                    return;
                }
                if (file.getFileName().toString().endsWith(".class") && Files.isRegularFile(file)) {
                    classes.put(root.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/"), file);
                }
            }
        }
        var index = new NativeDeclarations();
        for (var item : classes.entrySet()) {
            try (var stream = Files.newInputStream(item.getValue())) {
                index.readClass(item.getKey(), Files.size(item.getValue()), stream);
            }
        }
        if (index.declarations.isEmpty()) {
            return;
        }
        String artifact = HEX.formatHex(index.digest.digest());
        Files.createDirectories(directory);
        replace(facts, index.json(artifact));
        replace(binding, (artifact + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    private static void replace(Path path, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(path.getParent(), ".rote-", ".tmp");
        try {
            Files.write(temp, bytes);
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void put(ZipOutputStream output, String name, byte[] bytes) throws IOException {
        var entry = new ZipEntry(name);
        entry.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
        output.putNextEntry(entry);
        output.write(bytes);
        output.closeEntry();
    }

    /** Create a sibling archive without changing a signed or otherwise immutable input JAR. */
    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            throw new IllegalArgumentException("Expected one or more dependency JARs");
        }
        for (String arg : args) {
            if (!arg.endsWith(".jar") || arg.endsWith("-rote-index.jar")) {
                throw new IllegalArgumentException("Expected a dependency JAR");
            }
            writeSibling(Path.of(arg).toAbsolutePath());
        }
    }

    private static void writeSibling(Path binary) throws IOException {
        var name = binary.getFileName().toString();
        var target = binary.resolveSibling(name.substring(0, name.length() - 4) + "-rote-index.jar");
        if (Files.size(binary) > ARCHIVE_LIMIT) {
            throw new IOException("JAR exceeds Native Image declaration limit");
        }
        var index = new NativeDeclarations();
        try (var jar = new JarFile(binary.toFile(), false, JarFile.OPEN_READ, Runtime.version())) {
            if (jar.size() > ENTRY_LIMIT) {
                throw new IOException("Too many JAR entries");
            }
            var names = new HashSet<String>();
            for (var entries = jar.entries(); entries.hasMoreElements();) {
                var entry = entries.nextElement();
                if (JarFile.MANIFEST_NAME.equalsIgnoreCase(entry.getName()) && entry.getSize() > 1024 * 1024) {
                    throw new IOException("Oversized JAR manifest");
                }
                if (!names.add(entry.getName())) {
                    throw new IOException("Duplicate JAR entry");
                }
            }
            for (var entry : jar.versionedStream().filter(e -> e.getName().endsWith(".class")).sorted(
                            (a, b) -> a.getName().compareTo(b.getName())).toList()) {
                try (var in = jar.getInputStream(entry)) {
                    index.readClass(entry.getName(), entry.getSize(), in);
                }
            }
        }
        var sha = sha256();
        try (var in = Files.newInputStream(binary)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) != -1;) {
                sha.update(buffer, 0, n);
            }
        }
        String artifact = HEX.formatHex(sha.digest());
        try (var data = new java.io.ByteArrayOutputStream()) {
            try (var zip = new ZipOutputStream(data)) {
                // JPMS strips the version and classifier from Maven filenames. Keep these
                // metadata-only modules distinct from the binary and from each other.
                String manifest = "Manifest-Version: 1.0\r\nAutomatic-Module-Name: dev.elide.rote.index.a\r\n " + artifact + "\r\n\r\n";
                put(zip, JarFile.MANIFEST_NAME, manifest.getBytes(StandardCharsets.US_ASCII));
                put(zip, PREFIX + "artifact.sha256", (artifact + "\n").getBytes(StandardCharsets.US_ASCII));
                put(zip, PREFIX + "facts.json", index.json(artifact));
            }
            var file = Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW);
            try (file) {
                data.writeTo(file);
            } catch (IOException failure) {
                // Only remove our own incomplete output. CREATE_NEW protects a prior publication.
                Files.deleteIfExists(target);
                throw failure;
            }
        }
    }
}
