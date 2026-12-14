package com.aq.cfrselect.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/** Validation helpers for decompiled Java output files. */
final class JavaOutputs {
    private static final int TAIL_BYTES = 8192;

    private JavaOutputs() {
    }

    /**
     * Returns true when the file exists, is non-empty, and ends with a plausible Java
     * terminator. CFR can leave a partially written file behind when a dump is aborted;
     * such files must not be treated as completed output.
     */
    static boolean isComplete(Path file, Charset charset) {
        long size;
        try {
            if (!Files.isRegularFile(file)) return false;
            size = Files.size(file);
            if (size <= 0L) return false;
        } catch (IOException e) {
            return false;
        }

        int readSize = (int) Math.min(size, (long) TAIL_BYTES);
        long start = size - readSize;
        Charset effective = charset == null ? Charset.forName("UTF-8") : charset;
        int unit = codeUnitSize(effective.name());
        if (unit > 1 && start % unit != 0) start++;
        readSize = (int) (size - start);
        if (readSize <= 0) return false;

        byte[] tail = new byte[readSize];
        int offset = 0;
        try (SeekableByteChannel channel = Files.newByteChannel(file, StandardOpenOption.READ)) {
            channel.position(start);
            ByteBuffer buffer = ByteBuffer.wrap(tail);
            while (offset < tail.length) {
                int read = channel.read(buffer);
                if (read < 0) break;
                offset += read;
            }
        } catch (IOException e) {
            return false;
        }
        if (offset <= 0) return false;

        String text = new String(tail, 0, offset, effective).trim();
        if (text.isEmpty()) return false;
        char last = text.charAt(text.length() - 1);
        return last == '}' || last == ';';
    }

    /** Text-level equivalent of {@link #isComplete(Path, Charset)}. */
    static boolean isCompleteText(String text) {
        if (text == null) return false;
        int index = text.length() - 1;
        while (index >= 0 && Character.isWhitespace(text.charAt(index))) index--;
        if (index < 0) return false;
        char last = text.charAt(index);
        return last == '}' || last == ';';
    }

    static final int HEALTH_FAILED_METHOD = 1;
    static final int HEALTH_WHOLE_CLASS_FALLBACK = 2;
    static final int HEALTH_UNRESOLVED_TYPES = 4;

    /** Returns CFR's known incomplete-analysis markers for a generated source. */
    static int healthFlags(String text) {
        if (text == null) return 0;
        int flags = 0;
        if (text.contains("This method has failed to decompile")) {
            flags |= HEALTH_FAILED_METHOD;
        }
        if (text.contains("Exception performing whole class analysis")) {
            flags |= HEALTH_WHOLE_CLASS_FALLBACK;
        }
        if (text.contains("Could not load the following classes")) {
            flags |= HEALTH_UNRESOLVED_TYPES;
        }
        return flags;
    }

    private static int codeUnitSize(String charsetName) {
        String name = charsetName.toUpperCase(Locale.ROOT);
        if (name.contains("UTF-32")) return 4;
        if (name.contains("UTF-16") || name.contains("UNICODE")) return 2;
        return 1;
    }
}
