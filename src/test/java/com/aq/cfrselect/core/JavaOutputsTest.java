package com.aq.cfrselect.core;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class JavaOutputsTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void rejectsEmptyAndTruncatedFiles() throws Exception {
        File empty = temp.newFile("Empty.java");
        assertFalse(JavaOutputs.isComplete(empty.toPath(), StandardCharsets.UTF_8));

        File truncated = temp.newFile("Truncated.java");
        Files.write(truncated.toPath(),
                "class Truncated {\n    void run() {\n".getBytes(StandardCharsets.UTF_8));
        assertFalse(JavaOutputs.isComplete(truncated.toPath(), StandardCharsets.UTF_8));

        File complete = temp.newFile("Complete.java");
        Files.write(complete.toPath(),
                "class Complete {\n}\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(JavaOutputs.isComplete(complete.toPath(), StandardCharsets.UTF_8));

        File packageInfo = temp.newFile("package-info.java");
        Files.write(packageInfo.toPath(),
                "package com.acme;\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(JavaOutputs.isComplete(packageInfo.toPath(), StandardCharsets.UTF_8));
    }

    @Test
    public void handlesUtf16Output() throws Exception {
        File complete = temp.newFile("Utf16.java");
        Files.write(complete.toPath(),
                "class Utf16 {\n}\n".getBytes(Charset.forName("UTF-16")));
        assertTrue(JavaOutputs.isComplete(complete.toPath(), Charset.forName("UTF-16")));
    }

    @Test
    public void reportsKnownIncompleteMarkers() {
        assertEquals(JavaOutputs.HEALTH_FAILED_METHOD,
                JavaOutputs.healthFlags("/* This method has failed to decompile */"));
        assertEquals(JavaOutputs.HEALTH_WHOLE_CLASS_FALLBACK,
                JavaOutputs.healthFlags("/* Exception performing whole class analysis ignored. */"));
        assertEquals(JavaOutputs.HEALTH_UNRESOLVED_TYPES,
                JavaOutputs.healthFlags(" * Could not load the following classes:\n *  com.missing.Type"));
        assertEquals(0, JavaOutputs.healthFlags("class Clean {}"));
    }
}
