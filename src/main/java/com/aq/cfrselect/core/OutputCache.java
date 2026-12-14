package com.aq.cfrselect.core;

import com.aq.cfrselect.cli.CliOptions;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Fingerprint-backed cache for completed source outputs. */
final class OutputCache {
    private static final char VALUE_SEPARATOR = '|';

    private final Path cacheFile;
    private final CliOptions options;
    private final Charset outputCharset;
    private final Properties previous = new Properties();
    private final Properties current = new Properties();
    private final Set<Path> completed = Collections.newSetFromMap(
            new ConcurrentHashMap<Path, Boolean>());
    private final Map<Path, Integer> healthFlags = new ConcurrentHashMap<Path, Integer>();

    OutputCache(Path cacheFile, CliOptions options) {
        this.cacheFile = cacheFile.toAbsolutePath().normalize();
        this.options = options;
        this.outputCharset = Charset.forName(options.outputEncoding);
        if (Files.isRegularFile(this.cacheFile)) {
            try (InputStream in = Files.newInputStream(this.cacheFile)) {
                previous.load(in);
            } catch (IOException | IllegalArgumentException ignored) {
                previous.clear();
            }
        }
    }

    boolean tryReuse(DecompileUnit unit) {
        Path target = unit.outputTarget();
        if (!isCompleteFile(target)) return false;
        try {
            String fingerprint = unit.fingerprint(options);
            String cached = previous.getProperty(cacheKey(target));
            if (cached == null) return false;
            int separator = cached.lastIndexOf(VALUE_SEPARATOR);
            if (separator < 0 || !fingerprint.equals(cached.substring(0, separator))) {
                return false;
            }
            int flags = parseFlags(cached.substring(separator + 1));
            current.setProperty(cacheKey(target), fingerprint + VALUE_SEPARATOR + flags);
            healthFlags.put(target, flags);
            completed.add(target);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    void record(DecompileUnit unit, String source) {
        Path target = unit.outputTarget();
        completed.add(target);
        int flags = JavaOutputs.healthFlags(source);
        healthFlags.put(target, flags);
        try {
            current.setProperty(cacheKey(target),
                    unit.fingerprint(options) + VALUE_SEPARATOR + flags);
        } catch (IOException ignored) {
            // The output remains valid for this run; it will simply be rebuilt next time.
        }
    }

    boolean isCompleted(DecompileUnit unit) {
        return completed.contains(unit.outputTarget()) && isCompleteFile(unit.outputTarget());
    }

    boolean isCompleted(Path target) {
        Path normalized = target.toAbsolutePath().normalize();
        return completed.contains(normalized) && isCompleteFile(normalized);
    }

    boolean wasCompleted(Path target) {
        return completed.contains(target.toAbsolutePath().normalize());
    }

    int health(Path target) {
        Integer flags = healthFlags.get(target.toAbsolutePath().normalize());
        return flags == null ? 0 : flags.intValue();
    }

    void write() throws IOException {
        Files.createDirectories(cacheFile.getParent());
        Path temporary = cacheFile.resolveSibling("." + cacheFile.getFileName()
                + ".tmp-" + System.nanoTime());
        IOException failure = null;
        try {
            try (OutputStream out = Files.newOutputStream(temporary,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {
                current.store(out, "cfr-selective-dec output fingerprints");
            }
            try {
                Files.move(temporary, cacheFile, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, cacheFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            failure = e;
            throw e;
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanup) {
                if (failure != null) failure.addSuppressed(cleanup);
                else throw cleanup;
            }
        }
    }

    private int parseFlags(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String cacheKey(Path target) {
        return target.toAbsolutePath().normalize().toString();
    }

    private boolean isCompleteFile(Path path) {
        return JavaOutputs.isComplete(path, outputCharset);
    }
}
