package com.aq.cfrselect.core;

import org.benf.cfr.reader.api.ClassFileSource;
import org.benf.cfr.reader.bytecode.analysis.parse.utils.Pair;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Resolves JDK and tool class path classes that are not part of the analysed source. */
final class RuntimeClassFileSource implements ClassFileSource {
    private static final int MAX_CACHE_ENTRIES = 4096;
    private final ByteCache cache = new ByteCache(MAX_CACHE_ENTRIES);

    @Override
    public void informAnalysisRelativePathDetail(String usePath, String specPath) {
        // Runtime classes are immutable for the duration of the run.
    }

    @Override
    public Collection<String> addJar(String jarPath) {
        return Collections.emptyList();
    }

    @Override
    public String getPossiblyRenamedPath(String path) {
        return path;
    }

    @Override
    public Pair<byte[], String> getClassFileContent(String path) throws IOException {
        String normalized = SourceClassFileSource.normalize(path);
        if (normalized.isEmpty()) throw new IOException("Empty class path");
        byte[] cached = cache.get(normalized);
        if (cached != null) return Pair.make(cached, normalized);

        InputStream in = ClassLoader.getSystemResourceAsStream(normalized);
        if (in == null) {
            throw new IOException("Class not found on the runtime class path: " + normalized);
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            ArchiveLimits.copyLimited(in, out, ArchiveLimits.MAX_CLASS_BYTES, normalized);
            byte[] bytes = out.toByteArray();
            cache.put(normalized, bytes);
            return Pair.make(bytes, normalized);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // Read-only stream.
            }
        }
    }

    private static final class ByteCache {
        private final int maxEntries;
        private final LinkedHashMap<String, byte[]> entries =
                new LinkedHashMap<String, byte[]>(256, 0.75f, true);

        private ByteCache(int maxEntries) {
            this.maxEntries = maxEntries;
        }

        synchronized byte[] get(String key) {
            return entries.get(key);
        }

        synchronized void put(String key, byte[] value) {
            entries.put(key, value);
            while (entries.size() > maxEntries) {
                Map.Entry<String, byte[]> eldest = entries.entrySet().iterator().next();
                entries.remove(eldest.getKey());
            }
        }
    }
}
