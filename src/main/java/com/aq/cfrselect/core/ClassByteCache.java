package com.aq.cfrselect.core;

import java.util.LinkedHashMap;
import java.util.Map;

/** A small synchronized LRU cache for class bytes, shared by a class path. */
final class ClassByteCache {
    private final long maxBytes;
    private final int maxEntries;
    private final LinkedHashMap<String, byte[]> entries =
            new LinkedHashMap<String, byte[]>(256, 0.75f, true);
    private long bytes;

    ClassByteCache(long maxBytes, int maxEntries) {
        this.maxBytes = maxBytes;
        this.maxEntries = maxEntries;
    }

    synchronized byte[] get(String key) {
        return entries.get(key);
    }

    synchronized void put(String key, byte[] value) {
        if (value == null || value.length > maxBytes) return;
        byte[] previous = entries.put(key, value);
        if (previous != null) bytes -= previous.length;
        bytes += value.length;
        while ((bytes > maxBytes || entries.size() > maxEntries) && !entries.isEmpty()) {
            Map.Entry<String, byte[]> eldest = entries.entrySet().iterator().next();
            bytes -= eldest.getValue().length;
            entries.remove(eldest.getKey());
        }
    }
}
