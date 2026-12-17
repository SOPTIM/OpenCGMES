---
title: Configuration
sidebar_position: 3
---

# Configuration (`opencgmes.jsonc`)

This is the **canonical reference** for configuring CIMVocabCheck. Every form of CIMVocabCheck —
the [CLI](/cimvocabcheck/cli), the [CIMLangServer](/cimvocabcheck/language-server), and the
[CIMNotebook](/cimnotebook/overview) editors — reads the same `opencgmes.jsonc` file and the same
`cimvocabcheck` section described here.

## The file

CIMVocabCheck is configured by an `opencgmes.jsonc` file. All settings live under a top-level
`"cimvocabcheck"` section, so the same file can host configuration for other OpenCGMES tools:

A plain `opencgmes.json` (no comments) is also recognised, for tooling that generates config files
without JSONC support. If both exist in the same directory, `opencgmes.jsonc` wins.

```json
{
  "cimvocabcheck": {
    "schemasDirectory": "schemas/cgmes-3.0",
    "strictness": "default"
  }
}
```

JSON comments (`//`) and trailing commas are allowed.

### Discovery — nearest config wins

The file is discovered **git-style**: CIMVocabCheck walks **up** the directory tree from each
file being validated and uses the **nearest** `opencgmes.jsonc`. Different subtrees of a repository
can therefore use different configurations. The CLI auto-discovers upward from the current working
directory (or takes an explicit `--config`).

Generate a commented starter file with:

- **Editors:** the **CIMNotebook: Create Config File** command (VS Code Command Palette, or
  IntelliJ **Tools** menu).
- **CLI:** [`cimvocabcheck init`](/cimvocabcheck/cli).

:::warning No bundled default schema
If no config file is found (and the query declares no [`# [endpoint=...]`](/cimvocabcheck/endpoints)
directive), or the config sets no schemas, CIMVocabCheck performs a **syntax-only** check. There is
**no bundled default schema** — you must point it at your CGMES profiles for schema-based
validation. Other settings (like `strictness` and standard-vocabulary checking) still apply in
syntax-only mode.
:::

## Settings

| Key | Type | Default | Purpose |
| --- | --- | --- | --- |
| `schemasDirectory` | string | — | Directory of RDFS/profile files (`.rdf`, `.ttl`, `.owl`) |
| `schemas` | string[] | — | Explicit list of RDFS/profile files |
| `rdfArchitect` | string | — | Workspace name, or link, of an RDFArchitect to take the schema from |
| `strictness` | enum | `default` | How findings map to severities |
| `rules` | object | — | Per-check severity overrides, keyed by validation code |
| `namedGraphs` | object | — | Map graph IRIs / short names to profile IRIs |
| `prefixes` | object | *(built-in set)* | PREFIX declarations injected into queries |
| `standardVocabulary` | enum | `check` | Whether to typo-check `rdf`/`rdfs`/`owl`/`sh` terms |
| `cimNamespaces` | object | — | Map custom `cim` namespace URIs to a built-in profile shape |

All fields are optional. Paths are resolved **relative to `opencgmes.jsonc`**.

### `schemas` / `schemasDirectory`

Point at a directory or list individual files:

```json
{
  "cimvocabcheck": {
    "schemasDirectory": "schemas"
  }
}
```

```json
{
  "cimvocabcheck": {
    "schemas": [
      "schemas/61970-600-2_Equipment-AP-Voc-RDFS2020.rdf",
      "schemas/61970-600-2_Topology-AP-Voc-RDFS2020.rdf"
    ]
  }
}
```

If you omit both, no schema is loaded and validation is syntax-only (unless a
[`# [endpoint=...]`](/cimvocabcheck/endpoints) directive supplies one).

### `rdfArchitect`

Validate against the model as it is curated in a running
[RDFArchitect](https://github.com/SOPTIM/RDFArchitect) rather than against files on disk. The schema
is read over its public REST API, so no SPARQL endpoint and no access to its store are needed, and
it needs RDFArchitect 2.0 or later. Each schema of the workspace becomes a named graph named after
the schema.

**A workspace name** validates against that workspace **as you edit it** — the language server reads the
very working copy shown in the editor's RDFArchitect view, so a class you add there is known to the
next validation a few seconds later:

```json
{
  "cimvocabcheck": {
    "rdfArchitect": "cgmes-3.0"
  }
}
```

This is the form to use day to day. It needs the RDFArchitect view open in the IDE, which is what
tells the language server *which* instance and session to read (see
[live workspaces](#live-workspaces) below). Only the workspace name goes into the config — nothing
instance-specific, nothing secret.

**A link** pins a fixed source instead, and needs no editor:

```json
{
  "cimvocabcheck": {
    "rdfArchitect": "http://localhost:3000/?snapshot=ffPKWuq2hw8WKBRn5VwEOA"
  }
}
```

Either way it takes precedence over `schemas`/`schemasDirectory`, and profile detection,
named-graph mapping and typo-checking behave exactly as for files. What does change is
go-to-definition: there is no source file to open, so `Ctrl+Click` on a term shows that term in the
editor's RDFArchitect view — nothing is opened or written to disk
([VS Code](/cimnotebook/vscode#go-to-definition), [IntelliJ](/cimnotebook/intellij#go-to-definition)).

#### Live workspaces

RDFArchitect keeps one working copy **per browser session** and never publishes it, so a workspace is
only readable by whoever holds that session. The IDE extensions hand the session of the view they
embed to the language server, which then reads that workspace directly — no export, no snapshot, no
save step. Consequences worth knowing:

- The workspace must exist **in the window the editor shows**. Import it there (or use *Send Schema to
  RDFArchitect*); a workspace in some other browser tab is invisible.
- A name of the form `SNAPSHOT_<workspace>_<token>` — what RDFArchitect calls a loaded snapshot, and
  what you see in the address bar after opening one — is understood as that snapshot and loaded on
  its own, rather than looked for in the session. It does not change, so it never has to be
  re-imported; it still needs a connected view, though, because the name alone does not say which
  instance holds the snapshot. Use the snapshot **link** where there is no editor, e.g. in CI.
- "No RDFArchitect session is connected" means the view is open **and** the instance reports its
  session: an instance older than that support, or one whose deployment has not enabled the
  handshake, cannot answer. The editor's output log says which of the two it is.
- Changes are lost when the RDFArchitect instance restarts, exactly as they are for anything else
  you edit in the browser without exporting.
- Without a connected view, a bare workspace name cannot be resolved and CIMVocabCheck says so rather
  than silently validating against nothing.
- An instance that cannot be reached does not take the workspace out for the session: queries are
  checked for syntax only, the failure is reported once rather than on every attempt, and the schema
  is loaded as soon as the instance answers again — no reload by hand.
- The **CLI cannot use this form** — it has no browser and therefore no session. For CI, point
  `rdfArchitect` at a snapshot link, or use `schemas`/`schemasDirectory`.

The same source works per document, without touching the config, via the
[`# [rdfarchitect=...]`](/cimvocabcheck/endpoints) directive.

### `strictness`

Controls which findings are reported and how their severities are mapped:

| Level | Behaviour |
| --- | --- |
| `permissive` | Structural errors only (`SYNTAX_ERROR`, `UNKNOWN_CLASS`, `UNKNOWN_PROPERTY`, `UNKNOWN_VOCABULARY_TERM`, `INVALID_CARDINALITY`, `INVALID_CONSTRAINT_PARAMETER`, `INVALID_VALUE_RANGE`); semantic checks and hints suppressed |
| `default` | All findings as-is (errors are errors, warnings are warnings) |
| `strict` | Warnings promoted to errors — recommended for CI |
| `pedantic` | Warnings **and** infos/hints promoted to errors |

```json
{ "cimvocabcheck": { "strictness": "strict" } }
```

### `rules`

Overrides the severity of **individual checks**, keyed by
[validation code](/cimvocabcheck/validation-checks):

| Value | Behaviour |
| --- | --- |
| `off` | The check's findings are dropped entirely |
| `info` | Reported as a hint |
| `warn` | Reported as a warning |
| `error` | Reported as an error — fails validation |

```json
{
  "cimvocabcheck": {
    "strictness": "strict",
    "rules": {
      "PROPERTY_MAY_BE_ABSENT": "off",
      "UNKNOWN_TERM_IN_EXPRESSION": "info"
    }
  }
}
```

A code listed here keeps the configured severity **whatever the strictness level is**: it is
neither promoted by `strict`/`pedantic` nor filtered out by `permissive`. That is what makes the
override usable in CI — a hint you deliberately turned down to `info` would otherwise still fail
the build under `pedantic`, and a check you pinned to `error` would vanish under `permissive`.

An unknown code or severity is a configuration error: the CLI reports it and exits, and the
language server logs a warning and ignores the whole `rules` block. The same goes for the two
[input failures](/cimvocabcheck/validation-checks#input-failures), `UNREADABLE_INPUT` and
`ENGINE_FAILURE`: they report an input that was not validated, which always fails.

### `namedGraphs`

Maps named-graph IRIs (or short relative names) to one or more **profile version IRIs**. When set,
terms inside a `GRAPH <iri> {}` block are validated against only the mapped profiles:

```json
{
  "cimvocabcheck": {
    "namedGraphs": {
      "urn:uuid:my-equipment-graph": ["http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0"],
      "urn:uuid:my-topology-graph":  ["http://iec.ch/TC57/ns/CIM/Topology-EU/3.0"]
    }
  }
}
```

Each value is an **array**, so one graph can be validated against multiple profiles. Keys can be
**full absolute IRIs** or **short relative names** matching how you write the graph in the query —
a query using `FROM NAMED <EQ>` or `GRAPH <EQ> {}` matches the key `"EQ"`:

```json
{
  "cimvocabcheck": {
    "namedGraphs": {
      "EQ": ["http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0"],
      "TP": ["http://iec.ch/TC57/ns/CIM/Topology-EU/3.0"]
    }
  }
}
```

| Behaviour | When |
| --- | --- |
| All profiles, no `GRAPH_NOT_CONFIGURED` diagnostics | `namedGraphs` **not** set (default) |
| Per-graph profiles; graphs not in the map produce `GRAPH_NOT_CONFIGURED` | `namedGraphs` set |

:::tip Don't want to map graphs by hand?
When the schema is loaded from a [SPARQL endpoint](/cimvocabcheck/endpoints), this graph→profile
mapping is **auto-detected** from the data (each named graph is classified by its discriminating
terms), so you can skip `namedGraphs` entirely.
:::

### `prefixes`

Default `PREFIX` declarations injected into every SPARQL query/update that does not already declare
them, so you can write `cim:ACLineSegment` without repeating `PREFIX cim:` everywhere. When the
field is **absent**, this built-in set is used:

| Prefix | Namespace |
| --- | --- |
| `rdf` | `http://www.w3.org/1999/02/22-rdf-syntax-ns#` |
| `rdfs` | `http://www.w3.org/2000/01/rdf-schema#` |
| `owl` | `http://www.w3.org/2002/07/owl#` |
| `xsd` | `http://www.w3.org/2001/XMLSchema#` |
| `sh` | `http://www.w3.org/ns/shacl#` |
| `cim` | `http://iec.ch/TC57/CIM100#` |
| `md` | `http://iec.ch/TC57/61970-552/ModelDescription/1#` |

Providing an explicit `"prefixes"` object **replaces** the built-in set entirely:

```json
{
  "cimvocabcheck": {
    "prefixes": {
      "rdf":   "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
      "cim":   "http://iec.ch/TC57/CIM100#",
      "mycim": "http://example.com/my-extension#"
    }
  }
}
```

Use `{}` to disable automatic prefix injection entirely. Prefixes already declared inside the query
file are never overwritten.

### `standardVocabulary`

Controls typo-checking of terms in the **closed** standard vocabularies (`rdf`, `rdfs`, `owl`,
`sh`), validated against the official W3C vocabularies:

| Value | Behaviour |
| --- | --- |
| `check` (default) | Typos such as `rdf:typ` or `sh:minCountt` are reported as `UNKNOWN_VOCABULARY_TERM` (ERROR) |
| `ignore` | These namespaces are accepted without inspection (legacy behaviour) |

```json
{ "cimvocabcheck": { "standardVocabulary": "ignore" } }
```

Open annotation/datatype namespaces (`xsd`, `dcterms`, `dc`, `skos`, `dcat`, and the IEC extension
namespaces) are always accepted regardless of this setting. The vendored W3C vocabulary documents
are redistributed under the W3C Software and Document License.

### `cimNamespaces`

Schema files and endpoint graphs are only parsed if their `cim` namespace is known to CIMXML's
[`CimNamespaceFactoryRegistry`](/cimxml/compliance#cim-versions) — out of the box that's just the
three well-known CIM 16/17/18 namespaces. If your schema uses a **custom `cim` namespace** (a vendor
extension, an internal profile, a not-yet-standard CIM version), declare it here, mapping the
namespace URI to whichever built-in **profile shape** matches its ontology's conventions:

```json
{
  "cimvocabcheck": {
    "cimNamespaces": {
      "https://example.com/my-vendor-cim#": "cim17"
    },
    "schemasDirectory": "schemas/my-vendor-profiles"
  }
}
```

| Shape | Ontology convention | As used by |
| --- | --- | --- |
| `cim16` | `cims:isFixed` version IRIs, `{Profile}Version.shortName` keywords | CGMES 2.4.15 |
| `cim17` | `owl:versionIRI`, `dcat:keyword` | CGMES 3.0+ |
| `cim18` | Like `cim17`, plus CIM18's `DocumentHeader`-based header-profile detection | CIM 18 |

`CimProfile16`/`CimProfile17`/`CimProfile18` are parsing strategies, not code tied to their specific
namespace — reusing one of them for a custom namespace works as long as your ontology follows the
same convention. Most new vendor/extension profiles follow the modern `owl:versionIRI`/`dcat:keyword`
convention, so `cim17` is the right choice unless you know otherwise.

Registration happens as a side effect of loading the config, so it takes effect for schema files,
`--endpoint`/`# [endpoint=...]` loads, and any other schema source in the same process — you don't
need to declare it more than once. An unknown shape name (anything other than `cim16`/`cim17`/`cim18`)
fails config loading with a clear error naming the bad value.

:::note Writing your own `CimProfile`
If your ontology doesn't follow either built-in convention, `cimNamespaces` can't help — implement
`CimProfile` yourself and call `CimNamespaceFactoryRegistry.registerProfileFactory` from your own code
before CIMVocabCheck loads. See [CIMXML → Compliance](/cimxml/compliance#cim-versions).
:::

## Full example

```jsonc
{
  // CIMVocabCheck settings — see https://opencgmes.soptim.de/cimvocabcheck/configuration
  "cimvocabcheck": {
    "schemasDirectory": "schemas/cgmes-3.0",
    "strictness": "strict",
    "standardVocabulary": "check",
    "rules": {
      // Hints about optional properties matched outside OPTIONAL — off for this project.
      "PROPERTY_MAY_BE_ABSENT": "off"
    },
    "namedGraphs": {
      "EQ": ["http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0"],
      "TP": ["http://iec.ch/TC57/ns/CIM/Topology-EU/3.0"]
    },
    "prefixes": {
      "rdf": "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
      "cim": "http://iec.ch/TC57/CIM100#"
    }
  }
}
```

## See also

- [Validation checks](/cimvocabcheck/validation-checks) — the diagnostic codes these settings affect.
- [Endpoints](/cimvocabcheck/endpoints) — load the schema from a SPARQL endpoint instead of files.
- [CLI](/cimvocabcheck/cli) — `--config`, `--schema`, `--strictness` flags mirror these settings.
