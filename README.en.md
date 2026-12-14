# cfr-selective-dec

Languages: [简体中文](README.md) | [English](README.en.md)

A CFR-based batch decompiler for local Java auditing. It scans `.jar`, `.war`, class directories, and nested archives, filters classes by package prefix, then decompiles them in fixed-size batches with cache-aware retries.

## Features

- Decompile a single `.jar`, `.war`, classes directory, or a directory tree containing archives and `.class` files.
- Filter targets by one or more package prefixes, or omit filters to decompile every class.
- Handle common archive layouts:
  - `WEB-INF/classes`
  - `WEB-INF/lib/*.jar`
  - `BOOT-INF/classes`
  - `BOOT-INF/lib/*.jar`
- Recursively extract and process nested `.jar` and `.war` files, or skip them with `--no-nested`.
- Aggregate classes by top-level Java source within one input source, then process up to `256` source units per group without mixing archives.
- Reuse an existing `.java` only when its source-class, CFR-version, and output-option fingerprint matches.
- Split failed batches directly into single source units before permanent failure.
- Skip duplicate classes that map to the same final `.java` path and record them in `summary.txt`.
- Write `manifest.txt` with one source mapping for each generated `.java` file.
- Recover multi-release JAR variants (`META-INF/versions/<n>/`) and write each variant to its own entry path.
- Use CFR with `--hideutf false` and UTF-8 output by default.

### Performance (1.0.7+)

- **Direct archive reads** - CFR reads bytecode directly from the original JAR/WAR or class directory; the full source tree is no longer materialised on disk.
- **Whole-archive classpath** - package filters only control what is written, while unselected classes in the same archive remain available for type resolution. Nested WAR and Spring Boot dependency JARs are added to the classpath.
- **Shared byte cache** - a bounded LRU cache shared by one classpath avoids repeated ZIP reads and inflations.
- **In-memory output collection** - CFR output is collected through its `OutputSink` and written atomically to the task entry path, removing per-batch output directories and copies.
- **No silent inner-class skips** - CFR batch mode no longer skips classes that it considers inner classes, so obfuscator-flattened inner classes are not silently lost.
- **Output completeness checks** - only sources ending with `}` or `;` are committed and cached, so truncated files are never reused.
- **Declared-name output matching** - declared class names are matched to output, and classes sharing a declared name are kept in separate batches.
- **Batching and workers** - groups default to `256` source units and workers default to `min(8, CPUs)`.

### Performance (1.0.5+)

- **Configurable workers** - `--threads <n>` controls queue concurrency; the default is capped at `min(8, CPUs)`.
- **Source isolation** - each JAR, WAR, or class root has its own groups and classpath, preventing same-name classes from crossing archives.
- **Source-unit aggregation** - `InnerClasses`/`EnclosingMethod` attributes identify families without merging genuine top-level `$` classes.
- **Single archive preparation** - each source archive is opened once and its workspace is reused by retries.
- **Balanced groups** - groups are evenly sized without increasing CFR invocation count, avoiding `256+1` tails.
- **Safe cache** - class metadata and decompiler-option fingerprints invalidate stale output automatically.
- **Unit failure isolation** - one damaged class does not block other source units from the same archive.
- **Single-unit retries** - failed groups split directly into source units; binary backoff is not used.
- **Atomic output commits** - generated source is staged beside the target and then moved into place atomically.

### Performance (1.0.4+)

- **Single-pass directory walk** - merged two `Files.walk()` calls into one pass when scanning directories.
- **32 KB IO buffers** - stream copy buffers increased from 8 KB to 32 KB.
- **Streaming recursive delete** - `Files.walkFileTree()` replaces full-path-list collection.
- **Progress reporting** - each queue round prints `progress=completed/total percentage%`.

## Requirements

- JDK 8 or newer.
- Maven 3.6 or newer.

## Build

```bash
mvn clean package
```

The build produces:

```text
target/cfr-selective-dec.jar
```

The jar is a self-contained runnable artifact with CFR included.

## Quick Start

Decompile a WAR and only keep classes under `com.example`:

```bash
java -jar target/cfr-selective-dec.jar --input app.war --output out --packages com.example
```

Decompile a directory tree and include every class:

```bash
java -jar target/cfr-selective-dec.jar --input ./build-output --output out
```

Decompile multiple package prefixes:

```bash
java -jar target/cfr-selective-dec.jar --input app.jar --output out --packages com.foo,org.demo
```

## Usage

Named arguments:

```text
java -jar cfr-selective-dec.jar --input <path> --output <dir> [--packages <prefixes>] [options]
```

Positional arguments:

```text
java -jar cfr-selective-dec.jar <input.jar|input.war|input-dir> <output-dir> [package-prefixes...] [options]
```

### Options

| Option | Description |
| --- | --- |
| `-i, --input <path>` | Input `.jar`, `.war`, classes directory, or directory tree to scan. |
| `-o, --output <dir>` | Directory for generated `.java` files, `summary.txt`, and `manifest.txt`. |
| `-p, --packages <prefixes>` | Optional package prefixes. Use commas or semicolons to separate multiple prefixes. |
| `--output-encoding <charset>` | Output encoding for `.java` files. Default: `UTF-8`. |
| `--threads <n>` | Worker thread count. Default: `min(8, CPUs)`. |
| `--no-nested` | Skip nested JAR/WAR files when only application classes are needed. |
| `--keep-temp` | Keep temporary extracted archives for troubleshooting. |
| `--debug` | Print full exception stack traces and debug logs. |
| `-h, --help` | Show command help. |

> For large projects, set an explicit heap such as `java -Xmx8g -jar ...`. Multi-release classes under `META-INF/versions/<n>/` are written to their versioned entry paths.

### Package Filters

Package prefixes accept dot or slash notation:

```text
com.foo
com.foo,org.bar
com.foo;org.bar
com/foo
```

When using positional arguments, package prefixes can also be separated by spaces:

```bash
java -jar target/cfr-selective-dec.jar app.jar out com.foo org.bar
```

If `--packages` and positional package prefixes are omitted, all matching `.class` files are decompiled.

### Encoding

Use `--output-encoding` when auditing projects that need a non-UTF-8 source encoding:

```bash
java -jar target/cfr-selective-dec.jar app.jar out com.example --output-encoding GB18030
```

### Debugging

Use `--debug` to print full stack traces and internal debug messages:

```bash
java -jar target/cfr-selective-dec.jar --input app.war --output out --debug
```

Use `--keep-temp` when you need to inspect extracted nested archives:

```bash
java -jar target/cfr-selective-dec.jar --input app.war --output out --keep-temp
```

## How It Works

1. Scan the input path for `.class`, `.jar`, and `.war` files.
2. Normalize archive layouts such as `WEB-INF/classes` and `BOOT-INF/classes`.
3. Filter class entries by package prefix.
4. Isolate tasks by source archive or class root and aggregate inner classes into top-level source units.
5. Build a classpath that reads directly from the original archive or directory and includes nested dependency JARs.
6. Decompile up to `256` source units per group and collect results through CFR's `OutputSink`.
7. Match output by declared class name and write it to the task entry path.
8. Split failed batches directly into single source units before permanent failure.

## Summary Report

Each run writes `summary.txt` to the output directory. It includes:

- `group_size`: batch size used by the queue.
- `source_units`: Java source units after inner-class aggregation.
- `queue_tasks`: number of batch tasks submitted.
- `cache_hits`: classes reused through a valid fingerprint.
- `success`: classes with generated or cached `.java` output.
- `failed`: classes left unresolved after retries.
- `completed`: classes that reached a terminal state.
- `total`: unique class tasks after duplicate removal.
- `duplicates_skipped`: duplicate class tasks skipped before decompilation.
- `incomplete_methods`: source files containing CFR's failed-method marker.
- `whole_class_fallbacks`: source files that used CFR's whole-class analysis fallback.
- `unresolved_type_files`: source files containing `Could not load the following classes`, useful for spotting missing dependencies.
- `failed_classes`: unresolved class list.
- `incomplete_classes`: source files with failed methods, for review.
- `duplicate_classes`: skipped duplicates and the retained source.

## Manifest

Each run writes `manifest.txt` to the output directory. Each line maps a generated Java class to the source class location used for decompilation:

```text
com.example.Main /path/to/app.jar!com.example.Main
com.example.Main1 /path/to/com/example/Main1.class
```

Only classes with an existing non-empty `.java` output are included. Duplicate classes skipped during task collection are not listed separately; the retained source is used.

## Security Notes

The tool handles untrusted archives defensively:

- Archive entry names are validated to reject absolute paths, drive-letter paths, empty path segments, `.`, `..`, and NUL characters.
- Nested archives are copied to random temporary paths before processing.
- Limits are 1,000,000 total entries, depth 16, 10,000 nested archives, and 8 GiB extracted bytes.
- A class entry inside an archive is limited to 64 MiB and checked before it is read.
- Generated source files are written only under the configured output directory.
- Nested archives and large copies use fixed-size buffers instead of loading the whole file into memory.

## Third-party Notices

This project uses [CFR](https://www.benf.org/other/cfr/) through Maven.

CFR is distributed under the MIT License. See `THIRD_PARTY_NOTICES.md`.

The project includes a local patch of CFR 0.152's
`org.benf.cfr.reader.bytecode.analysis.types.JavaRefTypeInstance` to fix a
`NullPointerException` triggered by nested type-annotation paths.
