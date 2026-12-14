package com.aq.cfrselect.core;

import org.benf.cfr.reader.api.ClassFileSource;
import org.benf.cfr.reader.bytecode.analysis.parse.utils.Pair;

import java.io.IOException;
import java.util.Collection;

/**
 * Adds CFR's per-input class relocation on top of a shared, thread-safe class source.
 *
 * <p>CFR analyses a class by first loading the input path, then reloading the class by
 * its declared name. When a class lives at a different path than its declared name
 * (multi-release jars, renamed obfuscated entries), the reload must be redirected back
 * to the input path. A fresh wrapper is used for every batch so relocation state is
 * never shared between worker threads.</p>
 */
final class RelocatingClassFileSource implements ClassFileSource {
    private final ClassFileSource delegate;
    private Relocation relocation = Relocation.identity();

    RelocatingClassFileSource(ClassFileSource delegate) {
        this.delegate = delegate;
    }

    @Override
    public void informAnalysisRelativePathDetail(String usePath, String specPath) {
        relocation = Relocation.create(usePath, specPath);
    }

    @Override
    public Collection<String> addJar(String jarPath) {
        return delegate.addJar(jarPath);
    }

    @Override
    public String getPossiblyRenamedPath(String path) {
        return delegate.getPossiblyRenamedPath(path);
    }

    @Override
    public Pair<byte[], String> getClassFileContent(String path) throws IOException {
        String relocated = relocation.correct(path);
        if (relocated.equals(path)) {
            return delegate.getClassFileContent(path);
        }
        try {
            return delegate.getClassFileContent(relocated);
        } catch (IOException e) {
            // Not every dependency has a versioned/renamed variant; fall back to the
            // declared class path, matching CFR's own ClassFileSourceImpl behaviour.
            return delegate.getClassFileContent(path);
        }
    }

    private static final class Relocation {
        private final String pathPrefix;
        private final String classPath;
        private final String filePath;
        private final String classPrefix;
        private final String className;
        private final String classExtension;
        private final String filePrefix;
        private final String fileName;
        private final String fileExtension;

        private Relocation(String pathPrefix, String classPath, String filePath) {
            this.pathPrefix = pathPrefix;
            this.classPath = classPath;
            this.filePath = filePath;
            if (classPath == null || filePath == null) {
                this.classPrefix = null;
                this.className = null;
                this.classExtension = null;
                this.filePrefix = null;
                this.fileName = null;
                this.fileExtension = null;
            } else {
                this.classPrefix = prefixOf(classPath);
                String classFile = stripPrefix(classPath, classPrefix);
                int dot = classFile.lastIndexOf('.');
                this.classExtension = dot < 0 ? "" : classFile.substring(dot);
                this.className = dot < 0 ? classFile : classFile.substring(0, dot);
                this.filePrefix = prefixOf(filePath);
                String file = stripPrefix(filePath, filePrefix);
                int fileDot = file.lastIndexOf('.');
                this.fileExtension = fileDot < 0 ? "" : file.substring(fileDot);
                this.fileName = fileDot < 0 ? file : file.substring(0, fileDot);
            }
        }

        static Relocation identity() {
            return new Relocation(null, null, null);
        }

        static Relocation create(String usePath, String specPath) {
            if (usePath == null || specPath == null || usePath.equals(specPath)) {
                return identity();
            }
            if (usePath.endsWith(specPath)) {
                return new Relocation(
                        usePath.substring(0, usePath.length() - specPath.length()),
                        null, null);
            }
            return new Relocation(null, specPath, usePath);
        }

        String correct(String path) {
            if (pathPrefix != null) return pathPrefix + path;
            if (classPath == null) return path;
            if (path.startsWith(classPrefix) && path.endsWith(classExtension)) {
                String inner = path.substring(classPrefix.length(),
                        path.length() - classExtension.length());
                if (inner.equals(className)) return filePath;
                if (inner.startsWith(className) && inner.length() > className.length()
                        && inner.charAt(className.length()) == '$') {
                    return filePrefix + fileName
                            + inner.substring(className.length()) + fileExtension;
                }
            }
            return path;
        }

        private static String prefixOf(String path) {
            int slash = path.lastIndexOf('/');
            return slash < 0 ? "" : path.substring(0, slash + 1);
        }

        private static String stripPrefix(String path, String prefix) {
            return path.startsWith(prefix) ? path.substring(prefix.length()) : path;
        }
    }
}
