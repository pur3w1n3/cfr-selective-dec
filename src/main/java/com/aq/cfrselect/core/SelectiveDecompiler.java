package com.aq.cfrselect.core;

import com.aq.cfrselect.cli.CliOptions;
import com.aq.cfrselect.io.IoUtils;
import com.aq.cfrselect.matching.PackageMatcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class SelectiveDecompiler {
    private final CliOptions options;
    private final PackageMatcher matcher;
    private final Path tempRoot;
    private final SelectiveDecompilerSummary summary;

    public SelectiveDecompiler(CliOptions options) throws IOException {
        this.options = options;
        this.matcher = new PackageMatcher(options.packages);
        this.tempRoot = Files.createTempDirectory("cfr-selective-");
        this.summary = new SelectiveDecompilerSummary();
    }

    public int run() throws IOException, InterruptedException {
        try {
            Files.createDirectories(options.output);
            long collectStartedAt = System.nanoTime();
            SelectiveDecompilerTaskCollector collector =
                    new SelectiveDecompilerTaskCollector(options, matcher, tempRoot, summary);
            List<DecompileTask> tasks = collector.collect();
            long collectEndedAt = System.nanoTime();
            OutputCache outputCache = new OutputCache(
                    options.output.resolve(".cfr-select-cache.properties"), options);

            System.out.println("Matched unique class files: " + tasks.size());
            if (summary.duplicateUnits.get() > 0) {
                System.out.println("Skipped duplicate class files: " + summary.duplicateUnits.get());
            }

            SelectiveDecompilerExecutor executor =
                    new SelectiveDecompilerExecutor(options, summary, outputCache,
                            collector.nestedArchives());
            executor.runQueues(tasks);
            long decompileEndedAt = System.nanoTime();

            try {
                outputCache.write();
            } catch (IOException e) {
                System.err.println("Warning: failed to write output cache: " + e.getMessage());
                if (options.debug) e.printStackTrace(System.err);
            }
            writeManifest(tasks, options.output.resolve("manifest.txt"), outputCache);
            summary.write(options.output.resolve("summary.txt"));
            long finalizeEndedAt = System.nanoTime();

            if (summary.matchedClasses.get() > 0) {
                System.out.println("Finished: success=" + summary.decompiledUnits.get()
                        + " failed=" + summary.failedUnits.get()
                        + " incompleteMethods=" + summary.incompleteMethodUnits.get()
                        + " total=" + summary.matchedClasses.get());
            } else {
                System.out.println("No class files found to decompile.");
            }
            System.out.println("[timing] collect=" + elapsedMillis(collectStartedAt, collectEndedAt)
                    + "ms decompile=" + elapsedMillis(collectEndedAt, decompileEndedAt)
                    + "ms finalize=" + elapsedMillis(decompileEndedAt, finalizeEndedAt)
                    + "ms total=" + elapsedMillis(collectStartedAt, finalizeEndedAt) + "ms");
            return summary.failedUnits.get() == 0 ? 0 : 1;
        } finally {
            if (options.keepTemp) {
                System.out.println("Temporary files kept at: " + tempRoot);
            } else {
                IoUtils.deleteRecursively(tempRoot);
            }
        }
    }

    private static long elapsedMillis(long startNanos, long endNanos) {
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos);
    }

    private void writeManifest(List<DecompileTask> tasks, Path manifestFile,
                               OutputCache outputCache) throws IOException {
        List<DecompileTask> completedTasks = new ArrayList<DecompileTask>();
        for (DecompileTask task : tasks) {
            Path outputFile = task.outputDir.resolve(task.sourceEntryName);
            if (outputCache.wasCompleted(outputFile)) {
                completedTasks.add(task);
            }
        }
        Collections.sort(completedTasks, new Comparator<DecompileTask>() {
            @Override
            public int compare(DecompileTask a, DecompileTask b) {
                return a.className.compareTo(b.className);
            }
        });

        List<String> lines = new ArrayList<String>();
        Set<Path> scannedOutputs = new LinkedHashSet<Path>();
        for (DecompileTask task : completedTasks) {
            Path outputFile = task.outputDir.resolve(task.sourceEntryName)
                    .toAbsolutePath().normalize();
            if (scannedOutputs.add(outputFile)) {
                int health = outputCache.health(outputFile);
                if ((health & JavaOutputs.HEALTH_FAILED_METHOD) != 0) {
                    summary.incompleteMethodUnits.incrementAndGet();
                    summary.incompleteClasses.add(task.className);
                }
                if ((health & JavaOutputs.HEALTH_WHOLE_CLASS_FALLBACK) != 0) {
                    summary.wholeClassFallbackUnits.incrementAndGet();
                }
                if ((health & JavaOutputs.HEALTH_UNRESOLVED_TYPES) != 0) {
                    summary.unresolvedTypeUnits.incrementAndGet();
                }
            }
            lines.add(task.className + " " + task.sourceLocation);
        }
        Files.write(manifestFile, lines, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }

}
