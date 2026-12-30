---
title: Difference commands
---

# Compare and restore CIMXML snapshots

Give `cimxml2diff` a full base followed by one or more full snapshots. Each difference describes
the change from the same base. For example, to send two steady-state updates:

```bash
bin/cimxml2diff -s rdfs -o send base.xml morning.xml evening.xml
```

`send` contains an unchanged copy of `base.xml`, `morning.diff.xml` and `evening.diff.xml`.
The receiver can restore just the evening snapshot without the morning file:

```bash
bin/cimxml2full -s rdfs -o restored send/base.xml send/evening.diff.xml
```

This writes `restored/evening.xml`. Supply multiple differences in any order to recover one full
file per difference. The base is never included in the restored directory.

## Inputs and names

- `-s`, `--schema`: folder of matching header and model RDFS profiles. Folders and ZIPs are
  searched recursively as for [cimxml2jsonld](/cimxml-cli/input). Use the same profiles both ways.
- List individual `.xml` models as arguments. IDs must be distinct. The CIM namespace and
  profile set must match. The output keeps the target's modeling authority set, scenario time
  and version, even when they differ from the base. `Model.created` is set to the current time.
- `cimxml2diff` replaces earlier `Model.Supersedes` references with a single link to the base.
  A warning names each affected file and the previous IDs; `--quiet` hides it. The restored full
  model retains the new link. Each input to `cimxml2full` must point directly to the given base.
- The [library rules](/cimxml/difference-models) apply, including exact comparison of numeric
  spellings, precondition checks and rejection of anonymous nested values.
- A name such as `area_EQ_002.xml` becomes `area_EQDIFF_002.xml` and back. Other names gain
  `.diff` before `.xml`. Upper and lower case are kept. An externally supplied difference with
  neither convention gets `.full.xml` in place of `.xml` on restoration. Duplicate output names
  are refused.

## Output and errors

`-o`, `--output` names a **new directory**. An existing file or directory is never overwritten.
The commands stage the entire batch beside the destination, then publish the directory and
print `Done:` lines for its files. If a conversion fails, none of the batch is published, even
if earlier files were parsed successfully. The same applies to an interrupted run (Ctrl+C,
`docker stop`). Diagnostics go to stderr.

Exit codes: `0` success, `1` conversion or I/O error, `2` usage error. Use `-q` / `--quiet`
for errors only or `-v` / `--verbose` for individual parser warnings and stack traces. Use `-h`
for help and `-V` for the version. On Windows use the `.cmd` launchers. To use the JAR directly,
put the command name before the options, for example `java -jar cimxml-cli-<version>.jar cimxml2diff -h`.
The launchers accept `JAVA_OPTS` for JVM settings. Memory use depends on the base, the current
input and its changes; the other snapshots need not be held in memory.

With the [Docker image](/cimxml-cli/usage#docker), put the command name first as well:

```bash
docker run --rm -v "${PWD}:/work" ghcr.io/soptim/cimxml-cli:latest \
  cimxml2diff -s rdfs -o send base.xml morning.xml evening.xml
```
