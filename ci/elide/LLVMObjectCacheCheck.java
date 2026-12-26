package com.oracle.svm.core.graal.llvm;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class LLVMObjectCacheCheck {
    private static LLVMObjectCache open(Path library, String setting) {
        return LLVMObjectCache.open(library, LLVMObjectCache.class, List.of(setting));
    }

    private static String key(LLVMObjectCache cache, String... inputs) {
        return cache.key(0, inputs.length, i -> inputs[i].getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        Path library = Files.writeString(Path.of("test-library"), "library1");
        Path batch = Files.writeString(Path.of("batch.o"), "compiled object");
        Path restored = Path.of("restored.o");
        if (open(library, "target A") != null) {
            throw new AssertionError("The LLVM cache must be off by default");
        }
        System.setProperty("svm.llvmCache", "true");
        var cache = open(library, "target A");
        var first = key(cache, "foo", "bar");
        var second = key(cache, "bar", "foo");
        Files.writeString(library, "library2");
        if (first.equals(second) || first.equals(key(cache, "fo", "obar")) ||
            first.equals(key(open(library, "target A"), "foo", "bar"))) {
            throw new AssertionError("Cache key misses input order, framing or library identity");
        }
        Files.writeString(library, "library1");
        if (first.equals(key(open(library, "target B"), "foo", "bar"))) {
            throw new AssertionError("Cache key misses target settings");
        }
        cache.save(first, batch);
        if (!cache.restore(first, restored, 2) || Files.mismatch(batch, restored) != -1) {
            throw new AssertionError("Missing or incorrect cached object");
        }
        Files.delete(restored);
        var entries = Path.of("cache-check/graalvm/native-image/llvm-v1");
        Files.copy(entries.resolve(first), entries.resolve(second));
        byte[] corrupt = Files.readAllBytes(entries.resolve(first));
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(entries.resolve(first), corrupt);
        if (cache.restore(first, restored, 2) || cache.restore(second, restored, 2) || Files.exists(restored)) {
            throw new AssertionError("Accepted corrupted or transplanted object");
        }
        cache.save(first, batch);
        if (!cache.restore(first, restored, 2) || Files.mismatch(batch, restored) != -1) {
            throw new AssertionError("Failed to replace a damaged cache entry");
        }
    }
}
