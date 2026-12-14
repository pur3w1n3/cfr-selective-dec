package com.aq.cfrselect.core;

import org.benf.cfr.reader.api.ClassFileSource;
import org.benf.cfr.reader.bytecode.analysis.parse.utils.Pair;

import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Presents several archives as one class path. The primary source is the archive or
 * directory that owns the classes being decompiled; the remaining sources are nested
 * libraries of an application archive, so application classes can resolve their
 * dependencies instead of reporting them as missing.
 */
final class CompositeClassFileSource implements ClassFileSource {
    private static final int MAX_NEGATIVE_CACHE = 16384;

    private final SourceClassFileSource primary;
    private final List<ClassFileSource> sources;
    private final Set<String> missing = Collections.newSetFromMap(
            new ConcurrentHashMap<String, Boolean>());

    CompositeClassFileSource(SourceClassFileSource primary, List<ClassFileSource> sources) {
        if (sources.isEmpty()) {
            throw new IllegalArgumentException("Composite class source requires at least one source");
        }
        this.primary = primary;
        this.sources = sources;
    }

    void open() {
        try {
            primary.open();
        } catch (IOException e) {
            // Units whose entry cannot be resolved are reported as missing. Auxiliary
            // archives are opened lazily on first lookup.
        }
    }

    void close() {
        for (ClassFileSource source : sources) {
            if (source instanceof SourceClassFileSource) {
                ((SourceClassFileSource) source).close();
            }
        }
    }

    boolean canResolve(String entryName) {
        return primary.canResolve(entryName);
    }

    @Override
    public void informAnalysisRelativePathDetail(String usePath, String specPath) {
        // Each source resolves entry names and declared class names directly.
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
        if (missing.contains(normalized)) {
            throw new IOException("Class not found in class path: " + normalized);
        }
        IOException last = null;
        for (ClassFileSource source : sources) {
            try {
                return source.getClassFileContent(normalized);
            } catch (IOException e) {
                last = e;
            }
        }
        if (missing.size() < MAX_NEGATIVE_CACHE) missing.add(normalized);
        throw last == null
                ? new IOException("Class not found in class path: " + normalized)
                : last;
    }
}
