package com.aq.cfrselect.core;

import com.aq.cfrselect.archive.ArchiveNames;
import org.benf.cfr.reader.api.ClassFileSource;
import org.benf.cfr.reader.bytecode.analysis.parse.utils.Pair;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resolves class bytes directly from the source archive or class directory.
 *
 * <p>CFR asks for dependency classes by class path (for example
 * {@code com/example/Foo.class}). Serving those reads from the original archive avoids
 * materialising every selected class on disk and keeps unselected classes of the same
 * archive available for type resolution.</p>
 */
final class SourceClassFileSource implements ClassFileSource {
    private static final long MAX_CACHE_BYTES = 256L * 1024L * 1024L;
    private static final int MAX_CACHE_ENTRIES = 32768;

    private final Path archive;
    private final Path directoryRoot;
    private final Set<String> prefixes;
    private final ClassByteCache cache;
    private final String cachePrefix;
    private final Object zipLock = new Object();
    private volatile ZipFile zip;
    private volatile boolean closed;

    private SourceClassFileSource(Path archive, Path directoryRoot, Set<String> prefixes,
                                  ClassByteCache cache) {
        this.archive = archive;
        this.directoryRoot = directoryRoot;
        this.prefixes = prefixes;
        this.cache = cache;
        Path target = archive != null ? archive : directoryRoot;
        this.cachePrefix = target.toAbsolutePath().normalize() + "!";
    }

    static ClassByteCache newCache() {
        return new ClassByteCache(MAX_CACHE_BYTES, MAX_CACHE_ENTRIES);
    }

    static SourceClassFileSource forArchive(Path archive, Collection<String> prefixes,
                                            ClassByteCache cache) {
        Set<String> candidates = new LinkedHashSet<String>();
        if (prefixes != null) {
            for (String prefix : prefixes) {
                if (prefix != null && !prefix.isEmpty()) candidates.add(prefix);
            }
        }
        candidates.add(ArchiveNames.BOOT_CLASSES);
        candidates.add(ArchiveNames.WEB_CLASSES);
        candidates.add("");
        return new SourceClassFileSource(archive.toAbsolutePath().normalize(), null,
                candidates, cache == null ? newCache() : cache);
    }

    static SourceClassFileSource forDirectory(Path classPathRoot, ClassByteCache cache) {
        return new SourceClassFileSource(null, classPathRoot.toAbsolutePath().normalize(),
                Collections.<String>emptySet(), cache == null ? newCache() : cache);
    }

    void open() throws IOException {
        if (archive == null) return;
        ensureOpen();
    }

    private ZipFile ensureOpen() throws IOException {
        ZipFile current = zip;
        if (current != null) return current;
        synchronized (zipLock) {
            if (closed) throw new IOException("Class source already closed: " + archive);
            if (zip == null) zip = new ZipFile(archive.toFile());
            return zip;
        }
    }

    void close() {
        synchronized (zipLock) {
            closed = true;
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                    // Closing a read-only source is best effort.
                }
                zip = null;
            }
        }
    }

    boolean canResolve(String entryName) {
        String normalized = normalize(entryName);
        if (normalized.isEmpty()) return false;
        if (directoryRoot != null) {
            Path file = resolveDirectoryFile(normalized);
            return isUsableFile(file);
        }
        ZipFile current;
        try {
            current = ensureOpen();
        } catch (IOException e) {
            return false;
        }
        ZipEntry entry = findEntry(current, normalized);
        return entry != null && !entry.isDirectory()
                && (entry.getSize() < 0L || entry.getSize() <= ArchiveLimits.MAX_CLASS_BYTES);
    }

    @Override
    public void informAnalysisRelativePathDetail(String usePath, String specPath) {
        // The source resolves both entry names and declared class names directly.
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
        String normalized = normalize(path);
        if (normalized.isEmpty()) throw new IOException("Empty class path");

        if (directoryRoot != null) {
            Path file = resolveDirectoryFile(normalized);
            if (file != null && Files.isRegularFile(file)) {
                return Pair.make(readFile(file, normalized), normalized);
            }
            throw new IOException("Class not found: " + normalized);
        }

        ZipFile current = ensureOpen();
        ZipEntry entry = findEntry(current, normalized);
        if (entry != null && !entry.isDirectory()) {
            String cacheKey = cachePrefix + entry.getName();
            byte[] cached = cache.get(cacheKey);
            if (cached != null) return Pair.make(cached, normalized);
            byte[] bytes = readEntry(current, entry);
            cache.put(cacheKey, bytes);
            return Pair.make(bytes, normalized);
        }

        throw new IOException("Class not found in source: " + normalized);
    }

    private ZipEntry findEntry(ZipFile current, String normalized) {
        for (String prefix : prefixes) {
            ZipEntry entry = current.getEntry(prefix + normalized);
            if (entry != null) return entry;
        }
        return null;
    }

    private byte[] readEntry(ZipFile current, ZipEntry entry) throws IOException {
        long size = entry.getSize();
        if (size > ArchiveLimits.MAX_CLASS_BYTES) {
            throw new IOException("Class entry exceeds " + ArchiveLimits.MAX_CLASS_BYTES
                    + " bytes: " + archive + "!" + entry.getName());
        }
        int initial = size > 0L && size < 1024L * 1024L ? (int) size : 8192;
        ByteArrayOutputStream out = new ByteArrayOutputStream(initial);
        InputStream in = current.getInputStream(entry);
        try {
            ArchiveLimits.copyLimited(in, out, ArchiveLimits.MAX_CLASS_BYTES,
                    archive + "!" + entry.getName());
        } finally {
            closeQuietly(in);
        }
        return out.toByteArray();
    }

    private byte[] readFile(Path file, String source) throws IOException {
        long size = Files.size(file);
        if (size > ArchiveLimits.MAX_CLASS_BYTES) {
            throw new IOException("Class file exceeds " + ArchiveLimits.MAX_CLASS_BYTES
                    + " bytes: " + file);
        }
        String key = cachePrefix + file.toAbsolutePath().normalize();
        byte[] cached = cache.get(key);
        if (cached != null) return cached;
        InputStream in = new FileInputStream(file.toFile());
        byte[] bytes;
        try {
            bytes = readAll(in, source);
        } finally {
            closeQuietly(in);
        }
        cache.put(key, bytes);
        return bytes;
    }

    private byte[] readAll(InputStream in, String source) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        ArchiveLimits.copyLimited(in, out, ArchiveLimits.MAX_CLASS_BYTES, source);
        return out.toByteArray();
    }

    private Path resolveDirectoryFile(String normalized) {
        Path resolved = directoryRoot.resolve(normalized).toAbsolutePath().normalize();
        if (!resolved.startsWith(directoryRoot)) return null;
        return resolved;
    }

    private boolean isUsableFile(Path file) {
        if (file == null || !Files.isRegularFile(file)) return false;
        try {
            return Files.size(file) <= ArchiveLimits.MAX_CLASS_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // Read-only stream.
        }
    }

    /**
     * Normalizes class paths and tolerates the absolute paths CFR may supply for
     * directory inputs.
     */
    static String normalize(String entryName) {
        String normalized = entryName.replace('\\', '/');
        if (normalized.length() > 1 && normalized.charAt(1) == ':'
                && Character.isLetter(normalized.charAt(0))) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) normalized = normalized.substring(1);
        return normalized;
    }
}
