package com.aq.cfrselect.core;

import org.benf.cfr.reader.api.OutputSinkFactory;
import org.benf.cfr.reader.api.SinkReturns;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Collects CFR output in memory for one batch. Using a sink instead of CFR's file
 * dumper lets the caller decide the final output path, so classes with declared names
 * that differ from their archive entry (multi-release jars, renamed obfuscated classes)
 * are still written to the expected location.
 */
final class BatchOutputSinkFactory implements OutputSinkFactory {
    private final Map<String, String> sources = new ConcurrentHashMap<String, String>();
    private final Map<String, Exception> failures = new ConcurrentHashMap<String, Exception>();
    private final List<String> summaries = Collections.synchronizedList(new ArrayList<String>());
    private volatile boolean batchFailed;

    String sourceFor(String declaredEntryName) {
        return sources.get(SourceClassFileSource.normalize(declaredEntryName));
    }

    Exception failureFor(String inputKey) {
        return failures.get(SourceClassFileSource.normalize(inputKey));
    }

    void markBatchFailure() {
        batchFailed = true;
    }

    boolean batchFailed() {
        return batchFailed;
    }

    int sourceCount() {
        return sources.size();
    }

    List<String> summaries() {
        return new ArrayList<String>(summaries);
    }

    @Override
    public List<SinkClass> getSupportedSinks(SinkType sinkType, Collection<SinkClass> available) {
        if (sinkType == SinkType.JAVA) {
            return Collections.singletonList(SinkClass.DECOMPILED);
        }
        if (sinkType == SinkType.EXCEPTION) {
            return Collections.singletonList(SinkClass.EXCEPTION_MESSAGE);
        }
        if (sinkType == SinkType.SUMMARY) {
            return Collections.singletonList(SinkClass.STRING);
        }
        return Collections.emptyList();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Sink<T> getSink(SinkType sinkType, SinkClass sinkClass) {
        switch (sinkClass) {
            case DECOMPILED:
                return (Sink<T>) new Sink<SinkReturns.Decompiled>() {
                    @Override
                    public void write(SinkReturns.Decompiled value) {
                        String packageName = value.getPackageName();
                        String key = packageName == null || packageName.isEmpty()
                                ? value.getClassName()
                                : packageName.replace('.', '/') + "/" + value.getClassName();
                        sources.put(key + ".class", value.getJava());
                    }
                };
            case EXCEPTION_MESSAGE:
                return (Sink<T>) new Sink<SinkReturns.ExceptionMessage>() {
                    @Override
                    public void write(SinkReturns.ExceptionMessage value) {
                        String rawPath = value.getPath();
                        String path = rawPath == null
                                ? "" : SourceClassFileSource.normalize(rawPath);
                        Exception thrown = value.getThrownException();
                        if (thrown == null) thrown = new IOException(value.getMessage());
                        failures.put(path, thrown);
                    }
                };
            case STRING:
                return (Sink<T>) new Sink<String>() {
                    @Override
                    public void write(String value) {
                        if (value != null) summaries.add(value);
                    }
                };
            default:
                return (Sink<T>) new Sink<Object>() {
                    @Override
                    public void write(Object value) {
                        // Unsupported sink class.
                    }
                };
        }
    }
}
