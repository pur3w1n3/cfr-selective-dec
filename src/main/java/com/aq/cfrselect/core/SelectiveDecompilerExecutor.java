package com.aq.cfrselect.core;

import com.aq.cfrselect.cli.CliOptions;
import org.benf.cfr.reader.api.CfrDriver;
import org.benf.cfr.reader.api.ClassFileSource;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

final class SelectiveDecompilerExecutor {
    static final int GROUP_SIZE = 256;

    private final CliOptions options;
    private final Charset outputCharset;
    private final SelectiveDecompilerSummary summary;
    private final OutputCache outputCache;
    private final Map<Path, List<Path>> nestedArchives;
    private final Object logLock = new Object();
    private final ConcurrentMap<Path, Object> outputLocks = new ConcurrentHashMap<Path, Object>();
    private final AtomicLong taskSequence = new AtomicLong();

    private enum TaskOutcome { SUCCEEDED, FAILED, RETRY, SKIPPED }

    private final class TaskLogScope {
        private final String taskName;
        private final long startedAt;
        private TaskOutcome outcome;
        private String failureSuffix = "";

        private TaskLogScope(String taskName) {
            this.taskName = taskName;
            this.startedAt = System.nanoTime();
            logCreated(taskName);
        }

        private void succeed() { outcome = TaskOutcome.SUCCEEDED; }
        private void skip() { outcome = TaskOutcome.SKIPPED; }

        private void fail(String suffix) {
            outcome = TaskOutcome.FAILED;
            failureSuffix = suffix == null ? "" : suffix;
        }

        private void retry(String suffix) {
            outcome = TaskOutcome.RETRY;
            failureSuffix = suffix == null ? "" : suffix;
        }

        private void close() {
            if (outcome == null) fail(" unexpected-exit");
            switch (outcome) {
                case SUCCEEDED:
                    logSucceeded(taskName, startedAt);
                    break;
                case SKIPPED:
                    logSkipped(taskName);
                    break;
                case RETRY:
                    logRetry(taskName + failureSuffix, startedAt);
                    break;
                case FAILED:
                default:
                    logFailed(taskName + failureSuffix, startedAt);
                    break;
            }
        }
    }

    private static final class BatchResult {
        final int producedClasses;
        final List<DecompileUnit> remaining;
        final List<DecompileUnit> permanentFailures;

        BatchResult(int producedClasses, List<DecompileUnit> remaining,
                    List<DecompileUnit> permanentFailures) {
            this.producedClasses = producedClasses;
            this.remaining = remaining;
            this.permanentFailures = permanentFailures;
        }
    }

    private static final class WorkGroup {
        final List<DecompileUnit> units;
        final SourceWorkspace workspace;

        WorkGroup(List<DecompileUnit> units, SourceWorkspace workspace) {
            this.units = units;
            this.workspace = workspace;
        }
    }

    private static final class SubmittedGroup {
        final WorkGroup group;
        final Future<BatchResult> future;

        SubmittedGroup(WorkGroup group, Future<BatchResult> future) {
            this.group = group;
            this.future = future;
        }
    }

    SelectiveDecompilerExecutor(CliOptions options,
                                  SelectiveDecompilerSummary summary, OutputCache outputCache,
                                  Map<Path, List<Path>> nestedArchives) {
        this.options = options;
        this.summary = summary;
        this.outputCache = outputCache;
        this.nestedArchives = nestedArchives;
        this.outputCharset = Charset.forName(options.outputEncoding);
    }

    void runQueues(List<DecompileTask> tasks) throws IOException, InterruptedException {
        Map<String, List<DecompileTask>> tasksBySource = groupTasksBySource(tasks);
        List<List<WorkGroup>> groupsBySource = new ArrayList<List<WorkGroup>>();
        List<SourceWorkspace> workspaces = new ArrayList<SourceWorkspace>();
        int totalSourceUnits = 0;
        int cachedClasses = 0;

        try {
            ClassByteCache sharedByteCache = SourceClassFileSource.newCache();
            for (List<DecompileTask> sourceTasks : tasksBySource.values()) {
                List<DecompileUnit> units = DecompileUnit.group(sourceTasks);
                totalSourceUnits += units.size();
                List<DecompileUnit> pending = new ArrayList<DecompileUnit>();
                for (DecompileUnit unit : units) {
                    if (markCached(unit)) cachedClasses += unit.classCount();
                    else pending.add(unit);
                }
                if (pending.isEmpty()) continue;

                // Pending units may depend on cached units from the same source, so the source
                // class path must expose the complete archive or class root, not only the batch.
                SourceWorkspace workspace = new SourceWorkspace(units, nestedArchives,
                        sharedByteCache);
                workspaces.add(workspace);
                groupsBySource.add(partition(pending, GROUP_SIZE, workspace));
            }
        } catch (RuntimeException e) {
            for (SourceWorkspace created : workspaces) created.close();
            throw e;
        }

        summary.sourceUnits.set(totalSourceUnits);
        int threadCount = Math.max(1, options.threads);
        System.out.println("Queue executor: groupSize=" + GROUP_SIZE + " threads=" + threadCount
                + " sources=" + tasksBySource.size() + " sourceUnits=" + totalSourceUnits
                + " classes=" + tasks.size());

        int totalClasses = tasks.size();
        int completedTotal = cachedClasses;
        List<WorkGroup> currentGroups = interleave(groupsBySource);
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        try {
            int round = 0;
            while (!currentGroups.isEmpty()) {
                round++;
                summary.totalQueueTasks.addAndGet(currentGroups.size());
                long roundStartedAt = System.nanoTime();
                logInfo("[queue-round] round=" + round + " groups=" + currentGroups.size()
                        + " pendingClasses=" + countClasses(currentGroups)
                        + " maxGroupSize=" + maxGroupSize(currentGroups)
                        + " progress=" + completedTotal + "/" + totalClasses
                        + " " + (totalClasses > 0 ? completedTotal * 100 / totalClasses : 0) + "%");

                List<SubmittedGroup> submitted = new ArrayList<SubmittedGroup>(currentGroups.size());
                for (WorkGroup group : currentGroups) {
                    submitted.add(new SubmittedGroup(group, executor.submit(new GroupCallable(group))));
                }

                List<WorkGroup> nextGroups = new ArrayList<WorkGroup>();
                List<DecompileUnit> singleFailures = new ArrayList<DecompileUnit>();
                int roundProduced = 0;
                for (SubmittedGroup item : submitted) {
                    BatchResult result = await(item.future);
                    completedTotal += result.producedClasses;
                    roundProduced += result.producedClasses;
                    if (!result.permanentFailures.isEmpty()) {
                        completedTotal += markPermanentFailures(result.permanentFailures);
                    }
                    if (result.remaining.isEmpty()) continue;
                    if (item.group.units.size() == 1) {
                        singleFailures.addAll(result.remaining);
                    } else {
                        // Keep the proven direct-to-single retry strategy; no binary backoff.
                        nextGroups.addAll(partition(result.remaining, 1, item.group.workspace));
                    }
                }

                completedTotal += markReusableOutputs(singleFailures);
                List<DecompileUnit> permanentFailures = filterUnfinished(singleFailures);
                if (!permanentFailures.isEmpty()) {
                    completedTotal += markPermanentFailures(permanentFailures);
                }
                completedTotal += removeReusableOutputs(nextGroups);
                logInfo("[queue-round-done] round=" + round
                        + " producedClasses=" + roundProduced
                        + " remainingGroups=" + nextGroups.size()
                        + " progress=" + completedTotal + "/" + totalClasses
                        + " elapsed=" + formatElapsed(roundStartedAt));
                currentGroups = nextGroups;
            }
        } finally {
            executor.shutdown();
            if (!executor.awaitTermination(1, TimeUnit.MINUTES)) executor.shutdownNow();
            for (SourceWorkspace workspace : workspaces) workspace.close();
        }
    }

    private Map<String, List<DecompileTask>> groupTasksBySource(List<DecompileTask> tasks) {
        Map<String, List<DecompileTask>> result = new LinkedHashMap<String, List<DecompileTask>>();
        for (DecompileTask task : tasks) {
            String key = task.inputSource.sourceKey() + "\u0000"
                    + task.outputDir.toAbsolutePath().normalize();
            List<DecompileTask> sourceTasks = result.get(key);
            if (sourceTasks == null) {
                sourceTasks = new ArrayList<DecompileTask>();
                result.put(key, sourceTasks);
            }
            sourceTasks.add(task);
        }
        return result;
    }

    private List<WorkGroup> interleave(List<List<WorkGroup>> groupsBySource) {
        List<WorkGroup> result = new ArrayList<WorkGroup>();
        for (int index = 0; ; index++) {
            boolean added = false;
            for (List<WorkGroup> sourceGroups : groupsBySource) {
                if (index < sourceGroups.size()) {
                    result.add(sourceGroups.get(index));
                    added = true;
                }
            }
            if (!added) return result;
        }
    }

    private BatchResult await(Future<BatchResult> future) throws IOException, InterruptedException {
        try {
            return future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error) throw (Error) cause;
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException("Queue worker failed unexpectedly", cause);
        }
    }

    private BatchResult runGroup(WorkGroup workGroup) {
        List<DecompileUnit> group = workGroup.units;
        long taskId = nextTaskId();
        String taskName = "group#" + taskId + " units=" + group.size()
                + " classes=" + classCount(group) + " first=" + group.get(0).primary.entryName;
        TaskLogScope scope = new TaskLogScope(taskName);
        int producedClasses = 0;
        List<DecompileUnit> permanentFailures = new ArrayList<DecompileUnit>();
        List<DecompileUnit> availableUnits = new ArrayList<DecompileUnit>();

        try {
            workGroup.workspace.prepare();
            for (DecompileUnit unit : group) {
                IOException failure = workGroup.workspace.preparationFailure(unit);
                if (failure == null) {
                    availableUnits.add(unit);
                } else {
                    permanentFailures.add(unit);
                    debug("source unit preparation failed: " + unit.sourceEntry, failure);
                }
            }
            if (availableUnits.isEmpty()) {
                scope.fail(" source-prepare-failed units=" + permanentFailures.size());
                return new BatchResult(0, new ArrayList<DecompileUnit>(), permanentFailures);
            }

            BatchOutputSinkFactory output = runBatchInputs(availableUnits, workGroup.workspace);
            List<DecompileUnit> remaining = commitCollectedOutputs(availableUnits, output);
            producedClasses = classCount(availableUnits) - classCount(remaining);
            summary.decompiledUnits.addAndGet(producedClasses);

            if (remaining.isEmpty()) scope.succeed();
            else scope.retry(" remainingUnits=" + remaining.size());
            return new BatchResult(producedClasses, remaining, permanentFailures);
        } finally {
            summary.completedUnits.addAndGet(producedClasses);
            scope.close();
        }
    }

    private BatchOutputSinkFactory runBatchInputs(List<DecompileUnit> group,
                                                  SourceWorkspace workspace) {
        Map<String, String> optionsMap = new HashMap<String, String>();
        optionsMap.put("hideutf", "false");
        optionsMap.put("outputencoding", options.outputEncoding);
        optionsMap.put("silent", "true");
        // CFR skips classes that it considers inner classes when a batch has more than one
        // input. Obfuscated archives frequently contain flattened inner classes whose names
        // do not contain '$'; skipping them silently loses those classes and forces a costly
        // single-unit retry. Always analyse every explicit input.
        optionsMap.put("skipbatchinnerclasses", "false");

        List<String> inputs = new ArrayList<String>(group.size());
        for (DecompileUnit unit : group) inputs.add(workspace.inputFor(unit));

        BatchOutputSinkFactory output = new BatchOutputSinkFactory();
        try {
            ClassFileSource classFileSource =
                    new RelocatingClassFileSource(workspace.classFileSource());
            new CfrDriver.Builder().withClassFileSource(classFileSource)
                    .withOutputSink(output).withOptions(optionsMap).build().analyse(inputs);
        } catch (StackOverflowError e) {
            output.markBatchFailure();
            debug("group decompiler stack overflow: first=" + group.get(0).primary.entryName
                    + " units=" + group.size(), e);
        } catch (RuntimeException e) {
            output.markBatchFailure();
            debug("group decompiler failed: first=" + group.get(0).primary.entryName
                    + " units=" + group.size(), e);
        }
        return output;
    }

    private List<DecompileUnit> commitCollectedOutputs(List<DecompileUnit> group,
                                                        BatchOutputSinkFactory output) {
        List<DecompileUnit> remaining = new ArrayList<DecompileUnit>();
        if (output.batchFailed()) {
            remaining.addAll(group);
            return remaining;
        }
        for (DecompileUnit unit : group) {
            Exception failure = output.failureFor(unit.primary.entryName);
            if (failure != null) {
                debug("decompiler failure for " + unit.sourceEntry, failure);
            }
            String source = output.sourceFor(unit.primary.declaredEntryName);
            if (source == null
                    || failure != null
                    || !JavaOutputs.isCompleteText(source)) {
                remaining.add(unit);
                continue;
            }

            Path target = unit.outputTarget();
            boolean available;
            synchronized (outputLock(target)) {
                available = false;
                try {
                    writeAtomically(source, target);
                    outputCache.record(unit, source);
                    available = true;
                } catch (IOException e) {
                    debug("failed to commit output, will retry if still pending: " + target, e);
                }
            }
            if (!available) remaining.add(unit);
        }
        return remaining;
    }

    private void writeAtomically(String source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling("." + target.getFileName()
                + ".tmp-" + nextTaskId() + "-" + System.nanoTime());
        try {
            Files.write(temporary, source.getBytes(outputCharset));
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException e) {
                debug("failed to delete temporary output: " + temporary, e);
            }
        }
    }

    private boolean markCached(DecompileUnit unit) {
        if (!outputCache.tryReuse(unit)) return false;
        long taskId = nextTaskId();
        TaskLogScope scope = new TaskLogScope("cache-hit#" + taskId + " " + unit.sourceEntry);
        summary.decompiledUnits.addAndGet(unit.classCount());
        summary.completedUnits.addAndGet(unit.classCount());
        summary.cacheHits.addAndGet(unit.classCount());
        scope.skip();
        scope.close();
        return true;
    }

    private int markReusableOutputs(List<DecompileUnit> units) {
        int classes = 0;
        for (DecompileUnit unit : units) {
            if (hasReusableOutput(unit)) {
                int count = unit.classCount();
                summary.decompiledUnits.addAndGet(count);
                summary.completedUnits.addAndGet(count);
                classes += count;
            }
        }
        return classes;
    }

    private List<DecompileUnit> filterUnfinished(List<DecompileUnit> units) {
        List<DecompileUnit> unfinished = new ArrayList<DecompileUnit>();
        for (DecompileUnit unit : units) if (!hasReusableOutput(unit)) unfinished.add(unit);
        return unfinished;
    }

    private int removeReusableOutputs(List<WorkGroup> groups) {
        int classes = 0;
        for (int i = groups.size() - 1; i >= 0; i--) {
            WorkGroup group = groups.get(i);
            for (int j = group.units.size() - 1; j >= 0; j--) {
                DecompileUnit unit = group.units.get(j);
                if (hasReusableOutput(unit)) {
                    int count = unit.classCount();
                    summary.decompiledUnits.addAndGet(count);
                    summary.completedUnits.addAndGet(count);
                    classes += count;
                    group.units.remove(j);
                }
            }
            if (group.units.isEmpty()) groups.remove(i);
        }
        return classes;
    }

    private int markPermanentFailures(List<DecompileUnit> units) {
        int classes = 0;
        for (DecompileUnit unit : units) {
            if (hasReusableOutput(unit)) {
                int count = unit.classCount();
                summary.decompiledUnits.addAndGet(count);
                summary.completedUnits.addAndGet(count);
                classes += count;
                continue;
            }
            int count = unit.classCount();
            summary.failedUnits.addAndGet(count);
            summary.completedUnits.addAndGet(count);
            classes += count;
            for (DecompileTask member : unit.members) summary.failedClasses.add(member.displayName);
            logFailed("permanent-failure " + unit.sourceEntry, System.nanoTime());
        }
        return classes;
    }

    private boolean hasReusableOutput(DecompileUnit unit) {
        return outputCache.isCompleted(unit);
    }

    private Object outputLock(Path target) {
        Object existing = outputLocks.get(target);
        if (existing != null) return existing;
        Object created = new Object();
        Object previous = outputLocks.putIfAbsent(target, created);
        return previous == null ? created : previous;
    }

    private List<WorkGroup> partition(List<DecompileUnit> units, int batchSize,
                                      SourceWorkspace workspace) {
        List<WorkGroup> groups = new ArrayList<WorkGroup>();
        int balancedSize = balancedBatchSize(units.size(), batchSize);
        List<DecompileUnit> current = new ArrayList<DecompileUnit>();
        Set<String> declaredKeys = new LinkedHashSet<String>();
        for (DecompileUnit unit : units) {
            if (!current.isEmpty()
                    && (current.size() >= balancedSize || declaredKeys.contains(unit.declaredKey()))) {
                groups.add(new WorkGroup(new ArrayList<DecompileUnit>(current), workspace));
                current.clear();
                declaredKeys.clear();
            }
            current.add(unit);
            declaredKeys.add(unit.declaredKey());
        }
        if (!current.isEmpty()) {
            groups.add(new WorkGroup(new ArrayList<DecompileUnit>(current), workspace));
        }
        return groups;
    }

    static int balancedBatchSize(int itemCount, int maximumBatchSize) {
        if (itemCount <= 0) return Math.max(1, maximumBatchSize);
        if (maximumBatchSize < 1) throw new IllegalArgumentException("maximumBatchSize must be >= 1");
        long groupCount = (itemCount + (long) maximumBatchSize - 1L) / maximumBatchSize;
        return (int) ((itemCount + groupCount - 1L) / groupCount);
    }

    private int countClasses(List<WorkGroup> groups) {
        int count = 0;
        for (WorkGroup group : groups) count += classCount(group.units);
        return count;
    }

    private int classCount(List<DecompileUnit> units) {
        int count = 0;
        for (DecompileUnit unit : units) count += unit.classCount();
        return count;
    }

    private int maxGroupSize(List<WorkGroup> groups) {
        int max = 0;
        for (WorkGroup group : groups) max = Math.max(max, group.units.size());
        return max;
    }

    private void logCreated(String taskName) {
        if (!options.debug) return;
        synchronized (logLock) { System.out.println("[task-created] " + taskName); }
    }

    private void logSucceeded(String taskName, long startedAt) {
        if (!options.debug) return;
        synchronized (logLock) {
            System.out.println("[task-succeeded] " + taskName + " elapsed=" + formatElapsed(startedAt));
        }
    }

    private void logFailed(String taskName, long startedAt) {
        synchronized (logLock) {
            System.out.println("[task-failed] " + taskName + " elapsed=" + formatElapsed(startedAt));
        }
    }

    private void logRetry(String taskName, long startedAt) {
        if (!options.debug) return;
        synchronized (logLock) {
            System.out.println("[task-retry] " + taskName + " elapsed=" + formatElapsed(startedAt));
        }
    }

    private void logSkipped(String taskName) {
        if (!options.debug) return;
        synchronized (logLock) { System.out.println("[task-skipped] " + taskName); }
    }

    private void logInfo(String message) {
        synchronized (logLock) { System.out.println(message); }
    }

    private String formatElapsed(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) + "ms";
    }

    private long nextTaskId() { return taskSequence.incrementAndGet(); }

    private void debug(String message) {
        if (!options.debug) return;
        synchronized (logLock) { System.err.println("[debug] " + message); }
    }

    private void debug(String message, Throwable t) {
        if (!options.debug) return;
        synchronized (logLock) {
            System.err.println("[debug] " + message);
            t.printStackTrace(System.err);
        }
    }

    private final class GroupCallable implements Callable<BatchResult> {
        private final WorkGroup group;

        private GroupCallable(WorkGroup group) { this.group = group; }

        @Override
        public BatchResult call() { return runGroup(group); }
    }
}
