package com.aq.cfrselect.core;

import org.benf.cfr.reader.api.ClassFileSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Prepares one isolated class source for an archive or class directory. */
final class SourceWorkspace {
    private final List<DecompileUnit> units;
    private final CompositeClassFileSource source;
    private boolean prepared;
    private final Map<DecompileUnit, IOException> preparationFailures =
            new ConcurrentHashMap<DecompileUnit, IOException>();

    SourceWorkspace(List<DecompileUnit> units, Map<Path, List<Path>> nestedArchives) {
        this(units, nestedArchives, null);
    }

    SourceWorkspace(List<DecompileUnit> units, Map<Path, List<Path>> nestedArchives,
                    ClassByteCache sharedCache) {
        if (units.isEmpty()) {
            throw new IllegalArgumentException("Source workspace requires at least one unit");
        }
        this.units = units;
        InputSource representative = units.get(0).primary.inputSource;
        List<ClassFileSource> sources = new ArrayList<ClassFileSource>();
        ClassByteCache cache = sharedCache == null ? SourceClassFileSource.newCache() : sharedCache;
        SourceClassFileSource primary;
        if (representative instanceof ZipInputSource) {
            Path archive = ((ZipInputSource) representative).archive;
            primary = SourceClassFileSource.forArchive(archive, archivePrefixes(units), cache);
            sources.add(primary);
            for (Path nested : auxiliaryArchives(archive, nestedArchives)) {
                sources.add(SourceClassFileSource.forArchive(nested,
                        Collections.<String>emptyList(), cache));
            }
        } else {
            primary = SourceClassFileSource.forDirectory(representative.classPathRoot(), cache);
            sources.add(primary);
        }
        sources.add(new RuntimeClassFileSource());
        this.source = new CompositeClassFileSource(primary, sources);
    }

    synchronized void prepare() {
        if (prepared) return;
        prepared = true;
        source.open();
        for (DecompileUnit unit : units) {
            try {
                String entryName = unit.primary.entryName;
                if (!source.canResolve(entryName)) {
                    preparationFailures.put(unit,
                            new IOException("Missing class entry: " + entryName));
                }
            } catch (RuntimeException e) {
                preparationFailures.put(unit, new IOException(
                        "Failed to resolve class entry: " + unit.sourceEntry, e));
            }
        }
    }

    synchronized IOException preparationFailure(DecompileUnit unit) {
        return preparationFailures.get(unit);
    }

    String inputFor(DecompileUnit unit) {
        return unit.primary.entryName;
    }

    ClassFileSource classFileSource() {
        return source;
    }

    void close() {
        source.close();
    }

    private static List<Path> auxiliaryArchives(Path archive,
                                                Map<Path, List<Path>> nestedArchives) {
        if (nestedArchives == null) return Collections.emptyList();
        List<Path> result = nestedArchives.get(archive.toAbsolutePath().normalize());
        return result == null ? Collections.<Path>emptyList() : result;
    }

    private static Set<String> archivePrefixes(List<DecompileUnit> units) {
        Set<String> prefixes = new LinkedHashSet<String>();
        for (DecompileUnit unit : units) {
            for (DecompileTask member : unit.members) {
                if (member.inputSource instanceof ZipInputSource) {
                    String prefix = ((ZipInputSource) member.inputSource).entryPrefix;
                    if (prefix != null && !prefix.isEmpty()) prefixes.add(prefix);
                }
            }
        }
        return prefixes;
    }
}
