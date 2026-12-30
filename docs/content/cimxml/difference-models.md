---
title: Difference Models
sidebar_position: 5
---

# Difference Models

A **difference model** (IEC 61970-552) describes incremental changes to a base full model rather
than a complete snapshot. It carries triples to add (forward differences), triples to remove
(reverse differences), and optional preconditions that must already hold in the base model.
CIMXML represents both kinds of model as a [`CimDatasetGraph`](/cimxml/architecture).
Use `CimDifferenceModels` to create a difference or recover a full model, including its header.

## Converting complete models

Register the header and body [profiles](/cimxml/profiles-and-datatypes) on `parser` before reading
either file. Use the same registry when writing and reading the output: CIMXML carries the lexical
form of a literal and relies on the profiles for its datatype.

For both model kinds, the writer keeps header references such as `Model.DependentOn` and
`Model.Supersedes` as full IRIs. It writes `Model.profile` and `Model.modelingAuthoritySet`
as text. Registering the header profile makes the CIMXML parser read these values as IRIs;
without it they are strings.

```java
import de.soptim.opencgmes.cimxml.sparql.core.CimDifferenceModels;
import de.soptim.opencgmes.cimxml.writer.CimXmlWriter;
import java.nio.file.Path;

// In a method with a configured CimXmlParser:
var profiles = parser.getCimProfileRegistry();
var models = new CimDifferenceModels(profiles);
var writer = new CimXmlWriter();
var base = parser.parseCimModel(Path.of("base.xml"));
var target = parser.parseCimModel(Path.of("target.xml"));
var changes = models.difference(base, target);
var file = Path.of("difference.xml");
writer.writeRdfIdAwareCimModel(file, changes, false, profiles);

var restored = models.apply(base, parser.parseCimModel(file));
writer.writeRdfIdAwareCimModel(Path.of("restored.xml"), restored, false, profiles);
```

For multiple snapshots, compare each target with the same full base. Each difference can be
applied independently. Neither operation modifies its inputs. Keep the base open and unchanged
while using the restored body's `FastDeltaGraph` view. The generated difference owns its graphs.

- Use distinct model IRIs, the same CIM namespace and the same set of profile identifiers (in any
  order). Both outputs use the target's modeling authority set, even if it changed or is absent.
  Scenario time and version can differ. The operations do not sort or select files.
- `difference` replaces all original `Model.Supersedes` links with one link to the supplied
  base. For example, if version 3 supersedes version 2 and you compare it with version 1,
  both the difference and the restored full model link only to version 1. The original link
  to version 2 is lost. `apply` requires exactly one `rdf:resource` link to the supplied base.
  Both outputs retain the target ID, dependencies and other model metadata. The header type
  changes and `Model.created` is set to the current UTC time.
- `difference` compares exact RDF terms, so `1.0` and `1.00` are distinct. It emits empty
  preconditions and records every removed statement, including the type of a deleted object.
  `apply` checks preconditions and removals against the original body. It permits removing and
  re-adding a statement, but rejects additions still present after removals. A reference can
  remain when its object moves to another file, for example to a boundary model. The converter
  does not check where references resolve.
- Use a base graph with RDF term equality, as returned by `CimXmlParser`. If a Jena graph
  compares literals by value, `apply` can reject a lexical change such as `1.0` to `1.00`.
- Invalid changes raise `IllegalArgumentException` with the model identifier and reason.
  Anonymous nested values, untyped or multiply typed full-model objects and literals whose
  datatype the registry cannot restore are unsupported. An empty XML element yields an empty
  string, even for a property such as `Model.version`. Resource values must survive parsing as
  absolute IRIs. Invalid values raise an error naming the property; whitespace is never trimmed.
  These checks do not validate the exchange rules of a particular recipient.

Declare namespaces on the root `rdf:RDF` element: a namespace declared only on an inner
element can pass conversion but fail when the writer needs its prefix.

## Structure

When CIMXML parses a `DifferenceModel`, it splits the document into distinct named graphs — a
header plus the three difference containers (the `dm:forwardDifferences`, `dm:reverseDifferences`,
and `dm:preconditions` containers, each using `rdf:parseType="Statements"`):

```mermaid
graph TD
    DM["DifferenceModel<br/>CimDatasetGraph"]
    H["Header graph<br/>profile · supersedes · dependentOn"]
    F["Forward differences<br/>triples to add"]
    R["Reverse differences<br/>triples to remove"]
    P["Preconditions<br/>triples that must exist (optional)"]

    DM --> H
    DM --> F
    DM --> R
    DM --> P

    classDef lib fill:#009EE0,stroke:#14162B,color:#fff;
    class DM lib;
```

Access each container through the difference-model methods on `CimDatasetGraph`:

```java
if (diffModel.isDifferenceModel()) {
    Graph forwardDiffs   = diffModel.getForwardDifferences();
    Graph reverseDiffs   = diffModel.getReverseDifferences();
    Graph preconditions  = diffModel.getPreconditions();
}
```

Each accessor throws `IllegalStateException` if the dataset is not a difference model, so guard with
`isDifferenceModel()` first. A container omitted from the XML may return `null`; `apply` treats
it as empty.

## Applying a difference model to get only its body

`differenceModelToFullModel(predecessorFullModel)` applies the differences to a base full model and
returns the resulting graph:

```mermaid
flowchart LR
    Base["Base FullModel<br/>predecessor body"]
    Diff["DifferenceModel<br/>forward · reverse · preconditions"]
    Apply{{"differenceModelToFullModel()"}}
    Result["Resulting FullModel<br/>body graph"]

    Base --> Apply
    Diff --> Apply
    Apply --> Result

    classDef lib fill:#009EE0,stroke:#14162B,color:#fff;
    classDef tool fill:#E74890,stroke:#14162B,color:#fff;
    class Base,Diff,Result lib;
    class Apply tool;
```

```java
CimDatasetGraph baseModel = parser.parseCimModel(Path.of("base.xml"));
CimDatasetGraph diffModel = parser.parseCimModel(Path.of("difference.xml"));

Graph result = diffModel.differenceModelToFullModel(baseModel);
```

The result is a `FastDeltaGraph` over the base body — the differences are applied as a delta rather
than materialized into a new graph, which keeps large applications cheap (see
[Performance](/cimxml/performance)).

### Validation in the body-only method

Applying a difference model is checked, not blind. `differenceModelToFullModel` enforces:

- The receiver must be a difference model, and `predecessorFullModel` must be a full model —
  otherwise `IllegalStateException` / `IllegalArgumentException`.
- The predecessor's `Model` must be referenced in this model's `Model.Supersedes`.
- Every triple in the **preconditions** graph must already be present in the predecessor body;
  any missing precondition triples cause an `IllegalArgumentException` listing them.

:::note Forward + reverse = update
An update is expressed as a removal in the reverse differences plus an addition in the forward
differences for the same property. Reverse differences remove old triples; forward differences add
new ones. Preconditions let a producer assert the state it assumes before the change is applied.
:::

For the full end-to-end example with a base model, a difference model, and assertions on the
result, see the `differenceModelToFullModel` test referenced in [Library usage](/cimxml/library-usage).
