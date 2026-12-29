---
title: Query templates
sidebar_position: 4
---

# Query templates

CIM queries repeat themselves: every query on a `SynchronousMachine` needs the same
`IdentifiedObject`, `Equipment` and `RotatingMachine` patterns as the query on an
`AsynchronousMachine`. Query templates let you write those patterns once, in template files, and
include them wherever they are needed. Named graphs get placeholders, so one query runs against
whatever graph the project maps the placeholder to.

Templates work in `.rq`/`.sparql` files and in [notebook](/cimnotebook/notebooks) cells, in VS Code
and IntelliJ. CIMLangServer expands them before it validates a query and before it runs a cell, so
what you see checked is what runs.

## Directives

| Directive | Expands to |
| --- | --- |
| `{{include:<path>}}` | The content of the template file `<path>` |
| `{{include:<path>\|?subject=?machine}}` | The same, with every `?subject` of the template written as `?machine` |
| `{{graph:<name>}}` | The graph mapped to `<name>` in the config, e.g. `<http://example.org/graphs/EQ>` |

A query built from templates:

```sparql
{{include:templates/Namespaces.sparql}}

CONSTRUCT {
  ?synchronousMachine rdf:type cim:SynchronousMachine ;
                      cim:SynchronousMachine.type ?type .
  {{include:templates/RotatingMachine-Construct.sparql|?subject=?synchronousMachine}}
}
WHERE {
  GRAPH {{graph:example}} {
    ?synchronousMachine rdf:type cim:SynchronousMachine ;
                        cim:SynchronousMachine.type ?type .
    {{include:templates/RotatingMachine-Where.sparql|?subject=?synchronousMachine}}
  }
}
```

with `templates/RotatingMachine-Where.sparql`:

```sparql
OPTIONAL { ?subject cim:RotatingMachine.GeneratingUnit ?generatingUnit . }
OPTIONAL { ?subject cim:RotatingMachine.ratedS ?ratedS . }
```

### Includes

- **Paths** resolve against the template root (see [Configuration](#configuration)), not against
  the including file — the same path works in every query and in every template.
- **Parameters** rename a template's variables. Separate several with `|`:
  `{{include:t.sparql|?subject=?machine|?name=?machineName}}`. Only whole variables are renamed
  (`?subject` but not `?subjectName`), and never inside comments, strings or IRIs. A value may also
  be an IRI, a prefixed name or a literal: `?subject=<http://example.org/machine/1>`.
- **Nesting.** Templates may include other templates. A variable a template does not rename keeps
  the name its includer gave it, so `?subject` passes down a chain of includes unchanged; a
  parameter value that names a renamed variable takes its new name.
- **Shared variables.** A template variable that is not renamed is the same variable in the query
  and in every other include, so equal names join. Rename it per include to keep them apart.
- **Layout.** Included lines are indented like the directive, and a template's final line break is
  dropped, so the expanded query reads like hand-written SPARQL.

### Graph placeholders

`{{graph:<name>}}` stands for the graph mapped to `<name>` under `templates.graphs`. An IRI is
written into the query as `<iri>`; a value that already is a SPARQL term — `<iri>`, `?g` — is
written as is, so a placeholder can also be mapped to a variable to query every graph.

If the config also sets [`namedGraphs`](/cimvocabcheck/configuration#namedgraphs), key it by the
graph IRIs the placeholders stand for: the validator sees the expanded query, so
`{{graph:example}}` is checked as `<http://example.org/graphs/EQ>`. A graph missing from
`namedGraphs` is reported as `GRAPH_NOT_CONFIGURED` on the placeholder, and every term inside it
as unknown.

Directives are recognised in SPARQL code only. Inside a comment (`# {{include:…}}`), a string or an
IRI they are left alone.

## Configuration

Templates are configured in the `templates` block of the
[`cimvocabcheck` section](/cimvocabcheck/configuration#templates) of `opencgmes.jsonc`:

```jsonc
{
  "cimvocabcheck": {
    "schemasDirectory": "schemas/cgmes-3.0",
    "templates": {
      // Folder include paths resolve against, relative to this file (default: this file's folder).
      "root": ".",
      // Graph placeholder → graph IRI.
      "graphs": {
        "example": "http://example.org/graphs/EQ"
      }
    }
  }
}
```

With the layout below and `"root": "."`, `{{include:templates/Namespaces.sparql}}` reads
`templates/Namespaces.sparql` next to `opencgmes.jsonc`:

```
project/
├── opencgmes.jsonc
├── queries/
│   └── SynchronousMachine.sparql
└── templates/
    ├── Namespaces.sparql
    ├── RotatingMachine-Construct.sparql
    └── RotatingMachine-Where.sparql
```

In VS Code, the **Validation** section of the CIMNotebook sidebar edits both under **Query
templates**: click **Templates root** to browse for or type the folder, and use the buttons on
**Graph placeholders** to add, edit or remove mappings.

Without a `templates` block, include paths resolve against the folder of `opencgmes.jsonc` — or,
with no config at all, against the document's own folder — and no graph placeholder is mapped.

## Validation

The validator checks the expanded query and reports every finding where you wrote it:

- A finding in your own text is underlined as usual.
- A finding inside an included template is underlined on the `{{include:…}}` directive. The
  message names the template position, e.g.
  `[in template templates/RotatingMachine-Where.sparql:2:12]`, and the diagnostic's related
  information jumps there.
- A finding about the query as a whole, such as `UNSUPPORTED_DYNAMIC_PROPERTY` for a variable
  predicate, is shown on the query form keyword (`SELECT`, `CONSTRUCT`, …), not on the first
  include.
- A directive that cannot be expanded is a `TEMPLATE_ERROR`: a template file that does not exist,
  a graph placeholder without a mapping, an include cycle, a malformed parameter, or templates
  that are nested more than 32 levels deep or expand to too much text (10,000 includes or about
  5 million characters).

Hover, completion and go-to-definition resolve the prefixes the included templates declare, so a
query whose `PREFIX`es come from `{{include:templates/Namespaces.sparql}}` still gets them.

Template files are read from disk. When you save a template, the open documents that include
templates are validated again.

### Template files on their own

A template is usually not a complete query — a few triple patterns, some `OPTIONAL` blocks, a list
of `PREFIX`es — so on its own it would not parse. When the config has a `templates` block, a
stand-alone `.rq`/`.sparql` file that does not start with a query form (`SELECT`, `CONSTRUCT`,
`ASK`, `DESCRIBE`) or an update operation is validated as a **fragment**: it is checked as the body
of `SELECT * WHERE { … }`, after its `PREFIX`/`BASE` declarations. Unknown classes and properties,
datatype and enumeration errors are reported in the template itself. Checks that depend on the
query around the fragment are not: `PROPERTY_MAY_BE_ABSENT`, `QUERY_IMPLIED_TYPE`,
`PROJECTED_VARIABLE_UNBOUND` and `UNUSED_VARIABLE`.

Notebook cells are always validated as complete queries.

## Running notebook cells

A cell with templates runs the expanded query, read from the saved template files: unsaved changes
to a template are not used. A cell whose templates cannot all be expanded is not run: it fails with
`TEMPLATE_ERROR`, naming the first problem and its line. If the expanded query does not parse, the
error names the template position when the problem lies in included text, and the error details show
the expanded query with line numbers — the parser's line numbers refer to it.

To see what a query expands to, run **CIMNotebook: Explain Query (Algebra Plan)**: its `# Query`
section shows the expanded query.

## Limitations

- The [CLI](/cimvocabcheck/cli) and the language bindings do not expand templates yet; a query with
  directives fails their syntax check.
- Templates are SPARQL only; SHACL cells and Turtle files are not expanded.
- One graph mapping applies per `opencgmes.jsonc`; it cannot differ per notebook connection.
