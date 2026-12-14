# Third Party Notices

This project uses CFR via Maven dependency.

CFR is licensed under the MIT License. See:

- Maven coordinates: `org.benf:cfr`
- Upstream project: <https://www.benf.org/other/cfr/>

## Local CFR patch

`src/main/java/org/benf/cfr/reader/bytecode/analysis/types/JavaRefTypeInstance.java`
is a modified copy of CFR 0.152's class of the same name, MIT licensed.

The local change guards `Annotated.Iterator.moveNested()` against a null inner
annotated type. CFR 0.152 (and current upstream master at the time of writing)
throws `NullPointerException` while dumping classes whose type annotations contain
a nested-type path beyond the annotated type chain.

The patched class is compiled from source and the corresponding class files are
excluded from the `org.benf:cfr` Maven artifact during shading, so the patched
version is the one shipped in the standalone jar.

Upstream source:
<https://github.com/leibnitz27/cfr/blob/0.152/src/org/benf/cfr/reader/bytecode/analysis/types/JavaRefTypeInstance.java>
