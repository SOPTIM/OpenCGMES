---
title: Validation Checks
sidebar_position: 4
---

# Validation Checks

This is the **canonical catalogue** of the diagnostic codes CIMVocabCheck emits. The
[CLI](/cimvocabcheck/cli), [language server](/cimvocabcheck/language-server), and
[editor integrations](/cimnotebook/overview) all surface these same codes (a stable
`SparqlValidationCode` enum).

Each finding carries a **severity** (`ERROR`, `WARN`, `INFO`), a **code**, a human-readable
**message**, and — where resolvable — a **line/column** and the offending **term**. How severities
map to pass/fail is controlled by [`strictness`](/cimvocabcheck/configuration#strictness); the
severity of an individual check can be overridden (or the check switched off) with
[`rules`](/cimvocabcheck/configuration#rules). The two [input failures](#input-failures) are the
exception: they say an input was not validated at all, and no setting changes that.

The codes are a published contract: new ones are only ever added, never renamed or repurposed, and
they are enumerated in the machine-readable [report contract](/cimvocabcheck/report-contract).
Automation should switch on the code and ignore codes it does not recognise — never match on the
message text, which changes freely between releases.

## All codes at a glance

| Code | Severity | Category | Triggers when |
| --- | --- | --- | --- |
| `SYNTAX_ERROR` | ERROR | Syntax | The document is not syntactically valid SPARQL or Turtle |
| `UNKNOWN_CLASS` | ERROR | Existence | Class IRI not found in the selected profiles |
| `UNKNOWN_PROPERTY` | ERROR | Existence | Property IRI not found in the selected profiles |
| `UNKNOWN_VOCABULARY_TERM` | ERROR | Existence | Typo in a closed standard vocabulary (`rdf`/`rdfs`/`owl`/`sh`) |
| `NON_STANDARD_HEADER_TERM` | WARN | Existence | One of the non-standard `rdf:Statements*` terms of the IEC 61970-552 header, which never occur in data |
| `GRAPH_NOT_CONFIGURED` | WARN | Scope | `GRAPH <g>` used but `<g>` has no mapped profiles (named-graph scope only) |
| `UNSUPPORTED_DYNAMIC_PROPERTY` | WARN | Scope | Variable predicate / type-object that cannot be statically resolved |
| `PROPERTY_NOT_ALLOWED_FOR_CLASS` | ERROR | Semantic | Subject's type is not a subclass of any `rdfs:domain` of the property |
| `QUERY_IMPLIED_TYPE` | INFO | Semantic | Subject has no `rdf:type` but the property implies exactly one domain |
| `DATATYPE_MISMATCH` | WARN | Semantic | Literal object's datatype is incompatible with `rdfs:range` |
| `PROPERTY_MAY_BE_ABSENT` | INFO | Semantic | A property whose CIM multiplicity allows zero values is matched outside `OPTIONAL` |
| `INVALID_ENUM_VALUE` | ERROR | Semantic | Object IRI is not a member of the property's enumeration `rdfs:range` |
| `UNKNOWN_TERM_IN_EXPRESSION` | WARN | Existence | A constant IRI in a `FILTER`/`VALUES`/`BIND` expression is unknown to every index (class/property/enumeration member) |
| `NODE_KIND_INCOMPATIBLE_WITH_RANGE` | WARN | SHACL | `sh:nodeKind` conflicts with the property's `rdfs:range` |
| `DATATYPE_INCOMPATIBLE_WITH_RANGE` | WARN | SHACL | `sh:datatype` used on an object property (range is a class) |
| `CLASS_INCOMPATIBLE_WITH_RANGE` | WARN | SHACL | `sh:class` used on a datatype property (range is a literal type) |
| `INVALID_CARDINALITY` | ERROR | SHACL | A count constraint is self-contradictory — `sh:minCount` exceeds `sh:maxCount`, or `sh:qualifiedMinCount` exceeds `sh:qualifiedMaxCount` or the shape's `sh:maxCount` |
| `INVALID_CONSTRAINT_PARAMETER` | ERROR | SHACL | A constraint parameter is ill-formed — a count or length that is negative or not an `xsd:integer` literal, or an `sh:qualifiedValueShape` without `sh:qualifiedMinCount` or `sh:qualifiedMaxCount` |
| `INVALID_VALUE_RANGE` | ERROR | SHACL | A value-range constraint is self-contradictory — a lower bound (`sh:minInclusive`/`sh:minExclusive`) exceeds an upper bound (`sh:maxInclusive`/`sh:maxExclusive`), or `sh:minLength` exceeds `sh:maxLength` |
| `CARDINALITY_INCOMPATIBLE_WITH_MULTIPLICITY` | WARN | SHACL | `sh:minCount`/`sh:maxCount` cannot be satisfied given the property's declared CIM `cims:multiplicity` |
| `PROJECTED_VARIABLE_UNBOUND` | WARN | Variables | A `SELECT`/`DESCRIBE`/`CONSTRUCT`-template variable appears nowhere in the query body |
| `UNUSED_VARIABLE` | WARN | Variables | A variable bound in a triple pattern, `BIND`, or `VALUES` is never used anywhere else |

Plus the two [input failures](#input-failures), `UNREADABLE_INPUT` and `ENGINE_FAILURE`, which are
not checks.

:::note The "exists in another profile" hint
When a class or property does not exist in the *selected* profiles but **does** exist in another
loaded profile, the `UNKNOWN_CLASS` / `UNKNOWN_PROPERTY` annotation carries a
`foundInOtherProfiles` list naming where it lives — a hint that you may have the wrong profile in
scope rather than a real typo. Editors surface this as a hint on the underline. This is exactly what
fires when a term is used in the wrong named graph under per-graph scoping — see
[Endpoints → per-graph validation](/cimvocabcheck/endpoints) and
[`namedGraphs`](/cimvocabcheck/configuration#namedgraphs).
:::

## Existence checks

Every class and property IRI in the query or shapes graph is looked up in the schema index. These
fire regardless of how completely the schema annotates semantics:

- `UNKNOWN_CLASS` / `UNKNOWN_PROPERTY` — the IRI is not declared by any selected profile.
- `UNKNOWN_VOCABULARY_TERM` — a term in a **closed** standard vocabulary (`rdf`, `rdfs`, `owl`,
  `sh`) that the official W3C vocabulary does not define, e.g. `rdf:typ`, `owl:Clas`,
  `sh:minCountt`. This is checked in **every** position a term can appear — predicate, `rdf:type`
  object, and other object positions such as `sh:nodeKind sh:IRII` or `sh:severity sh:Violatio`.
  The XSD datatype namespace is likewise a closed set, so a typo'd `sh:datatype xsd:strng` is
  reported here too (valid XSD 1.1 datatypes and `rdf:langString` are accepted).
  Controlled by [`standardVocabulary`](/cimvocabcheck/configuration#standardvocabulary).
- `UNKNOWN_TERM_IN_EXPRESSION` (WARN) — a constant IRI used in a `FILTER`, `VALUES`, or `BIND`
  expression that is unknown to every schema index (class, property, and enumeration member). It is
  a warning, not an error, because such a constant can legitimately be an instance IRI the schema
  does not track. Open-namespace terms are accepted.
- `NON_STANDARD_HEADER_TERM` (WARN) — see below.

**Non-standard header terms.** The IEC 61970-552 / 600-2 model header RDFS defines four terms
directly in the closed `rdf:` namespace: `rdf:Statements`, `rdf:Statements.subject`,
`rdf:Statements.predicate` and `rdf:Statements.object`. They are not RDF terms. The UML-to-RDFS
generator produced them because it could not use the standard reification terms. They also never
occur in instance data: CIMXML difference models carry plain triples inside
`rdf:parseType="Statements"` containers (see [Difference models](/cimxml/difference-models)), so a
query pattern or shape path that names one can never match.

Each use is reported as `NON_STANDARD_HEADER_TERM`: in SPARQL once per term, in SHACL once per term
and shape, wherever it appears (`sh:path`, `sh:in`, `sh:class`, …). Deactivated shapes are skipped.
It is a separate warning rather than an `UNKNOWN_VOCABULARY_TERM` typo, because the official ENTSO-E
header shapes use these terms on purpose. To validate those shapes unchanged without the warning,
switch it off with [`rules`](/cimvocabcheck/configuration#rules):
`"rules": { "NON_STANDARD_HEADER_TERM": "off" }`. A misspelling such as `rdf:Statements.subjekt` is
still an `UNKNOWN_VOCABULARY_TERM`. The genuine W3C reification terms (`rdf:Statement`,
`rdf:subject`, `rdf:predicate`, `rdf:object`) are ordinary RDF terms and are not reported.

**Enumeration members.** CGMES enumeration values — individuals typed by an enumeration class, e.g.
`cim:WindGenUnitKind.offshore` — are indexed as a distinct kind of term. Used correctly in object
position (`?u cim:WindGeneratingUnit.windGenUnitType cim:WindGenUnitKind.offshore`) they are
recognised, not flagged. Using one where a class is expected (after `rdf:type`) or as a predicate is
reported with a message that names it as an enumeration value rather than a missing class/property.
A wrong value in object position — a typo, or a member of a different enumeration — is reported as
`INVALID_ENUM_VALUE` (see [Semantic checks](#semantic-checks)).

## Semantic checks

When the schema index carries `rdfs:domain`, `rdfs:range`, or `rdfs:subClassOf` (as loaded from
real CGMES RDFS files), these additional checks run:

- `PROPERTY_NOT_ALLOWED_FOR_CLASS` — the subject's `rdf:type` is not a subclass of any
  `rdfs:domain` of the property; also fires when adjacent path-chain segments have disjoint
  range/domain sets.
- `QUERY_IMPLIED_TYPE` (INFO) — the subject carries no explicit `rdf:type` but the property has
  exactly one domain, so the type is implied.
- `DATATYPE_MISMATCH` — a literal object's datatype is incompatible with the property's
  `rdfs:range`.
- `INVALID_ENUM_VALUE` — a URI object used for a property whose `rdfs:range` is an enumeration is
  not one of that enumeration's members (e.g. a misspelt `cim:WindGenUnitKind.offshroe`). Fires only
  when *every* declared range is an enumeration with members in scope, so instance IRIs of ordinary
  object properties are never flagged. The same check applies to enumeration values compared against
  a variable in a `FILTER(?kind = cim:…)` / `FILTER(?kind IN (…))` expression or supplied via a
  `VALUES` row, when the variable's property context is a known enumeration.

- `PROPERTY_MAY_BE_ABSENT` (INFO) — a property whose CIM `cims:multiplicity` allows zero values
  (`0..1`, `0..n`) is matched in the query's **mandatory** clause. Every triple pattern outside
  `OPTIONAL` is an inner join, so such a pattern silently removes each solution whose subject does
  not carry that optional attribute — the classic reason a CGMES query returns fewer rows than
  expected. See [below](#optional-property-hints) for when it fires.

`rdfs:subClassOf` traversal is transitive and cycle-safe across the union of all profiles in scope.

## Unused-variable checks

Two schema-independent warnings catch variables that are declared but never meaningfully used —
typically a typo (`?nmae` vs `?name`) or a leftover from a query edit. Because they need no schema,
they also fire in the syntax-only fallback (no config, unreachable endpoint):

- `PROJECTED_VARIABLE_UNBOUND` — a variable in the result surface (an explicit `SELECT` list, a
  `CONSTRUCT` template, a `DESCRIBE` list) that does not appear anywhere in the query body
  (`WHERE` / `BIND` / `VALUES`). It is unbound in every result row.
- `UNUSED_VARIABLE` — a variable bound in a triple pattern, `BIND`, or `VALUES` that occurs exactly
  once in its scope: never projected, filtered on, ordered/grouped by, or otherwise reused. A
  deliberately unused pattern variable is idiomatically written as a blank node (`[]`).

The check stays quiet on idiomatic SPARQL — no warning is raised for:

- variables under `SELECT *` / `DESCRIBE *` (everything is projected), or anywhere in an `ASK`
  body (a pure existence test);
- single-use variables inside `EXISTS` / `NOT EXISTS` / `MINUS` bodies (existence tests too),
  although occurrences there do count as *uses* of outer variables;
- variable predicates (`?s ?p ?o`), `GRAPH ?g` / `SERVICE ?s` names, and sub-`SELECT` projections
  joined into the outer scope — none of which can be replaced by a blank node;
- SHACL pre-bound variables in embedded constraint SPARQL (`$this`, `?value`, `$PATH`,
  `$shapesGraph`, `$currentShape`), which the SHACL engine binds before evaluation.

Each `SELECT` scope is analyzed independently, mirroring SPARQL's sub-query semantics. SPARQL
Update requests are not checked. Both findings are `WARN`, so
[`strictness`](/cimvocabcheck/configuration#strictness) `permissive` suppresses them and `strict`
turns them into errors.

:::tip Lenience policy — silent when the schema is silent
A semantic check is **skipped** when the schema doesn't carry the information it needs: no
`rdfs:domain` → no domain/implied-type check; no `rdfs:range` (or a class range) → no datatype
check; inverse/alternative/repetition path operators → path-chain check skipped for that segment.
See [Known limitations](/cimvocabcheck/limitations) for the full policy.
:::

### Optional-property hints

Roughly two thirds of the properties in a CGMES profile declare a lower bound of zero, and
requiring one is frequently deliberate ("only the units that declare a governor"). So
`PROPERTY_MAY_BE_ABSENT` is a hint, never an error, and it is raised only where wrapping the
pattern in `OPTIONAL` would be a meaningful edit — that is, when **all** of the following hold:

- The triple is **matched**, not produced: `CONSTRUCT` and `INSERT`/`DELETE` template triples are
  skipped.
- The triple is in the **mandatory root clause**. A triple already inside `OPTIONAL`, a `UNION`
  branch, `MINUS`, or `EXISTS`/`NOT EXISTS` sits in a scope the author chose.
- The **object is a plain variable**. A constant or literal object is a deliberate value filter,
  where requiring the property to be present is the point.
- That object variable is **not otherwise constrained** by a `FILTER`, `BIND`, or `VALUES` — same
  reasoning: the query already depends on the value existing.
- The **subject is bound elsewhere** in the mandatory clause, or is a constant IRI. If the pattern
  is the only thing binding the subject, making it optional would leave nothing to join against.

One hint is emitted per attribute per subject. As everywhere else, a schema that declares no
`cims:multiplicity` for the property produces no finding.

```sparql
SELECT ?line ?name ?description WHERE {
  ?line a cim:ACLineSegment ;
        cim:IdentifiedObject.name        ?name ;        # 1..1 — quiet
        cim:IdentifiedObject.description ?description . # 0..1 — PROPERTY_MAY_BE_ABSENT
}
```

Switch it off for a project with `"rules": { "PROPERTY_MAY_BE_ABSENT": "off" }` — see
[Configuration → rules](/cimvocabcheck/configuration#rules).

## SHACL property-shape checks

Two passes run over a SHACL shapes graph (see [Known limitations](/cimvocabcheck/limitations#shacl-structural-checks-vs-sparql-validated)
for the full breakdown). On every property shape (any blank node with `sh:path`):

- `NODE_KIND_INCOMPATIBLE_WITH_RANGE` — `sh:nodeKind` forces a non-literal but `rdfs:range` is a
  datatype (or vice versa).
- `DATATYPE_INCOMPATIBLE_WITH_RANGE` — `sh:datatype` on a property whose range is a class.
- `CLASS_INCOMPATIBLE_WITH_RANGE` — `sh:class` on a property whose range is a literal datatype.
- `INVALID_CARDINALITY` — `sh:minCount` exceeds `sh:maxCount`, or `sh:qualifiedMinCount` exceeds
  `sh:qualifiedMaxCount` or `sh:maxCount`. The values that conform to the qualified shape are a subset
  of all values, so they can never outnumber the overall upper bound.
- `INVALID_CONSTRAINT_PARAMETER` — `sh:minCount`, `sh:maxCount`, `sh:qualifiedMinCount`,
  `sh:qualifiedMaxCount`, `sh:minLength` or `sh:maxLength` is negative or not an `xsd:integer`
  literal (e.g. `"1"` or `1.0`), or an `sh:qualifiedValueShape` has neither qualified count (at
  least one is mandatory). An ill-formed value is reported only here, never also as a
  contradiction. These are checked on node shapes as well as property shapes.
- `CARDINALITY_INCOMPATIBLE_WITH_MULTIPLICITY` (WARN) — the shape's `sh:minCount`/`sh:maxCount`
  cannot be satisfied given the property's declared CIM `cims:multiplicity`: a `sh:minCount` above
  the schema's upper bound, or a `sh:maxCount` below its lower bound. A shape that is merely
  *stricter* than the schema (the usual profile-tightening pattern) is accepted — only genuine
  contradictions are flagged.

### Value constraints

Beyond the range checks, several value-level SHACL constraints are validated:

- **`sh:in`** — every URI member of the value list is checked. When the property's range is a known
  enumeration, a member that is not one of its values is reported as `INVALID_ENUM_VALUE`;
  otherwise a member that is unknown to every index (class, property, enumeration member) is flagged
  as a missing term. Literal members are skipped. An `sh:in` in a `sh:qualifiedValueShape` without
  an `sh:path` of its own is checked against the range of the property shape that holds it; when that
  range is unknown or a datatype, members outside the namespaces of the schema are data values (for
  example profile IRIs as `dcterms:conformsTo` values) and are not checked.
- **`sh:hasValue`** — when the property's range is a known enumeration, a required value that is not
  one of its members is reported as `INVALID_ENUM_VALUE`.
- **`sh:datatype`** — a value in the XSD namespace that is not a valid XSD 1.1 datatype is reported
  as `UNKNOWN_VOCABULARY_TERM` (e.g. `xsd:strng`).
- **Value ranges** — `sh:minInclusive` / `sh:minExclusive` / `sh:maxInclusive` / `sh:maxExclusive`
  are checked for a self-contradiction: a lower bound above an upper bound (and, when either bound is
  exclusive, a lower bound *equal* to an upper bound, which admits no value) → `INVALID_VALUE_RANGE`.
- **String lengths** — `sh:minLength` above `sh:maxLength` admits no string → `INVALID_VALUE_RANGE`.
  Equal bounds are fine (exactly that length).

### Target and property-reference constraints

Predicates whose value names a CIM **property** by IRI are existence-checked, reporting
`UNKNOWN_PROPERTY` for an unknown term (the common `rdf:type` and other standard terms are
accepted):

- **`sh:targetSubjectsOf`** / **`sh:targetObjectsOf`** — the target property must exist.
- **`sh:equals`** / **`sh:disjoint`** / **`sh:lessThan`** / **`sh:lessThanOrEquals`** — the paired
  property must exist.
- **`sh:ignoredProperties`** — every property in the list (used with `sh:closed`) must exist.

### Deactivated shapes

A shape carrying `sh:deactivated true` is skipped entirely — none of the checks above run on it.

### Shape-structure terms

Shape-structure findings (`sh:targetClass`, `sh:class`, `sh:path` against the schema) reuse the
existence codes above. Three kinds of term are **not** checked against the CIM schema, so they are
never falsely reported as unknown: standard-vocabulary classes (e.g. `rdf:List`, `rdfs:Resource`),
terms the shapes file declares itself (any URI subject of `rdf:type`, `rdfs:subClassOf`,
`rdfs:subPropertyOf`, `rdfs:domain`, or `rdfs:range`), and the `sh:path` / `sh:class` of a custom
constraint component's parameters or validators (`sh:parameter`, `sh:nodeValidator`,
`sh:propertyValidator`) — which declare a parameter rather than reference a CIM term. A
closed-namespace *typo* in class position (e.g. `sh:Fooo`) or in a `sh:path` (e.g. `sh:path rdf:typ`)
is still reported, as `UNKNOWN_VOCABULARY_TERM`. Embedded SPARQL (`sh:sparql`, `sh:target`,
`sh:validator`, `sh:rule`) is extracted and validated with the full SPARQL check set; its findings
are mapped back to positions in the Turtle source.

## Input failures

Every code above is a finding **about an input's content**. These two say instead that **an input
was not validated at all**, so the CLI reported nothing about its content:

| Code | Triggers when |
| --- | --- |
| `UNREADABLE_INPUT` | An input file could not be read: it is missing or unreadable, or its name cannot be encoded on this platform |
| `ENGINE_FAILURE` | CIMVocabCheck failed while validating the input. That is a bug in the tool, not in the input; stderr names the file and carries the stack trace to report |

They behave differently from the checks:

- **They are always `ERROR`**, so the input is invalid and the run exits `1`. A file that was never
  checked must not pass a CI gate. [`strictness`](/cimvocabcheck/configuration#strictness) does not
  change that, `permissive` included.
- **They cannot be configured.** Naming one in [`rules`](/cimvocabcheck/configuration#rules) is a
  configuration error, not a silent no-op.
- **They are the only finding that input gets.** It has no position and no term.
- **The rest of the batch is unaffected.** Every other input is still validated and reported,
  which matters when one call validates a whole project, as the language bindings do.

They appear in every report format like any other finding, so they show up in GitLab Code Quality
and GitHub code scanning too. Automation that only needs to know whether an input was validated can
check for these two codes.

## See also

- [Configuration → strictness](/cimvocabcheck/configuration#strictness) — promote warnings to
  errors for CI.
- [Configuration → rules](/cimvocabcheck/configuration#rules) — change or switch off the severity
  of an individual check.
- [Known limitations](/cimvocabcheck/limitations) — what is intentionally not checked, and why.
- [API reference](/cimvocabcheck/api) — the `SparqlValidationAnnotation` record these codes live on.
