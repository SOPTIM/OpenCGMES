/*
 *    Copyright (c) 2026 SOPTIM AG
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 *
 *    SPDX-License-Identifier: Apache-2.0
 */

package de.soptim.opencgmes.cimxml.sparql.core;

import static de.soptim.opencgmes.cimxml.CimHeaderVocabulary.TYPE_DIFFERENCE_MODEL;
import static de.soptim.opencgmes.cimxml.CimHeaderVocabulary.TYPE_FULL_MODEL;

import de.soptim.opencgmes.cimxml.CimHeaderVocabulary;
import de.soptim.opencgmes.cimxml.graph.CimModelHeader;
import de.soptim.opencgmes.cimxml.graph.FastDeltaGraph;
import de.soptim.opencgmes.cimxml.rdfs.CimProfileRegistry;
import de.soptim.opencgmes.cimxml.rdfs.CimProfileRegistry.PropertyInfo;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.jena.datatypes.RDFDatatype;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.irix.IRIException;
import org.apache.jena.irix.IRIx;
import org.apache.jena.sparql.core.Quad;
import org.apache.jena.sparql.graph.GraphFactory;
import org.apache.jena.sparql.graph.GraphWrapper;
import org.apache.jena.sparql.graph.NodeConst;
import org.apache.jena.vocabulary.RDF;

/**
 * Converts between full and difference datasets with a single full model as their common base.
 * Both inputs must use the same CIM namespace and profiles. The result
 * retains the second model's identity and metadata, sets Model.Supersedes to the base IRI and
 * updates Model.created to the current UTC time. Anonymous values are unsupported.
 */
public final class CimDifferenceModels {
  private static final Node TYPE = RDF.type.asNode();
  private static final Node CREATED = NodeFactory.createURI(CimHeaderVocabulary.NS_MD
      + "Model.created");
  private static final Set<Node> CONTAINERS = Set.of(
      CimHeaderVocabulary.GRAPH_PRECONDITIONS, CimHeaderVocabulary.GRAPH_FORWARD_DIFFERENCES,
      CimHeaderVocabulary.GRAPH_REVERSE_DIFFERENCES);

  private final CimProfileRegistry registry;

  /**
   * Constructs a converter using the same datatype mappings as the CIMXML reader.
   *
   * @param registry registry used to parse the inputs and read back the serialized results
   */
  public CimDifferenceModels(CimProfileRegistry registry) {
    this.registry = Objects.requireNonNull(registry);
  }

  /**
   * Compares RDF terms, including literal lexical forms, in two full model bodies.
   * Replaces all target Model.Supersedes links with a single link to the supplied base.
   * Applying the difference retains this link, not the target's original predecessors.
   *
   * @param base reference full model
   * @param target full model with a distinct ID, regardless of its original predecessors
   * @return an independent difference dataset with empty preconditions
   * @throws IllegalArgumentException if the models are incompatible or cannot be represented
   */
  public CimDatasetGraph difference(CimDatasetGraph base, CimDatasetGraph target) {
    var header = validatePair(base, target, TYPE_FULL_MODEL);
    var properties = registry.getPropertiesAndDatatypes(header.getProfiles());
    validateBody(base.getModelHeader().getModel(), base.getBody(), properties);
    validateBody(header.getModel(), target.getBody(), properties);
    var forward = minus(target.getBody(), base.getBody());
    var reverse = minus(base.getBody(), target.getBody());

    var result = new LinkedCimDatasetGraph();
    result.addGraph(CimHeaderVocabulary.GRAPH_PRECONDITIONS, GraphFactory.createGraphMem());
    result.addGraph(CimHeaderVocabulary.GRAPH_FORWARD_DIFFERENCES, forward);
    result.addGraph(CimHeaderVocabulary.GRAPH_REVERSE_DIFFERENCES, reverse);
    return complete(result, base, target, TYPE_DIFFERENCE_MODEL);
  }

  private static Graph minus(Graph left, Graph right) {
    var result = GraphFactory.createGraphMem();
    left.stream().filter(t -> !containsExact(right, t)).forEach(result::add);
    return result;
  }

  // Some Jena graphs match literals by value, even for a fully bound pattern.
  private static boolean containsExact(Graph graph, Triple t) {
    return graph.stream(t.getSubject(), t.getPredicate(), t.getObject()).anyMatch(t::equals);
  }

  /**
   * Applies one difference to its declared base, checking preconditions and changes first.
   * Neither input is modified. Keep the base open and unchanged while using the result.
   * Use a base graph with RDF term equality, as returned by the CIMXML parser. A graph
   * comparing literals by value can cause the delta view to reject a lexical-only change.
   *
   * @param base reference full model
   * @param difference difference model whose sole predecessor is the base
   * @return a full dataset with its own header and a delta view of the base body
   * @throws IllegalArgumentException if the models are incompatible or a change is invalid
   */
  public CimDatasetGraph apply(CimDatasetGraph base, CimDatasetGraph difference) {
    var header = validatePair(base, difference, TYPE_DIFFERENCE_MODEL);
    var model = header.getModel();
    var properties = registry.getPropertiesAndDatatypes(header.getProfiles());
    var original = base.getBody();
    validateBody(base.getModelHeader().getModel(), original, properties);

    // Own the edits, but borrow the base. FastDeltaGraph.close() closes all three graphs.
    var body = new FastDeltaGraph(new GraphWrapper(original) {
      @Override
      public void close() {
        // The caller owns the base.
      }
    });
    orEmpty(difference.getPreconditions()).stream().forEach(t -> {
      validateStatement(model, t, properties);
      if (!containsExact(original, t)) {
        throw invalid(model, "missing precondition: " + t);
      }
    });
    orEmpty(difference.getReverseDifferences()).stream().forEach(t -> {
      validateStatement(model, t, properties);
      if (!containsExact(original, t)) {
        throw invalid(model, "removal absent from base: " + t);
      }
      body.delete(t);
    });
    orEmpty(difference.getForwardDifferences()).stream().forEach(t -> {
      if (body.contains(t)) {
        throw invalid(model, "addition already present after removals: " + t);
      }
      body.add(t);
    });
    validateBody(model, body, properties);
    return complete(new LinkedCimDatasetGraph(body), base, difference, TYPE_FULL_MODEL);
  }

  private static Graph orEmpty(Graph graph) {
    return Objects.requireNonNullElse(graph, Graph.emptyGraph);
  }

  private CimModelHeader validatePair(CimDatasetGraph base, CimDatasetGraph other, Node type) {
    var source = validateHeader(base, TYPE_FULL_MODEL);
    var target = validateHeader(other, type);
    var id = target.getModel();
    if (source.getModel().equals(id)) {
      throw invalid(id, "same model ID as base");
    }
    if (!source.getCimNamespace().equals(target.getCimNamespace())) {
      throw invalid(id, "CIM namespace differs from base");
    }
    if (!source.getProfiles().equals(target.getProfiles())) {
      throw invalid(id, "profiles differ from base");
    }
    var parents = target.getSupersedes();
    if (type.equals(TYPE_DIFFERENCE_MODEL) && !parents.equals(Set.of(source.getModel()))) {
      throw invalid(id, "expected only Model.Supersedes " + source.getModel() + ", got " + parents);
    }
    return target;
  }

  private CimModelHeader validateHeader(CimDatasetGraph dataset, Node expected) {
    if (!dataset.isFullModel() && !dataset.isDifferenceModel()) {
      throw new IllegalArgumentException("Missing header: expected " + expected.getLocalName());
    }
    var header = dataset.getModelHeader();
    var id = header.getModel();
    if (!id.isURI() || !header.contains(id, TYPE, expected)) {
      throw invalid(id, "expected " + expected.getLocalName() + " with an IRI");
    }
    boolean full = expected.equals(TYPE_FULL_MODEL);
    dataset.listGraphNodes().forEachRemaining(name -> {
      if (!name.equals(expected) && !Quad.isDefaultGraph(name)
          && (full || !CONTAINERS.contains(name))) {
        throw invalid(id, "unexpected graph: " + name);
      }
    });
    if (!full && !dataset.getDefaultGraph().isEmpty()) {
      throw invalid(id, "unexpected statements outside difference containers");
    }
    var properties = registry.getHeaderPropertiesAndDatatypes(header.getCimNamespace());
    header.stream().forEach(t -> {
      validateStatement(id, t, properties);
      if (!id.equals(t.getSubject()) || (TYPE.equals(t.getPredicate())
          && !expected.equals(t.getObject()))) {
        throw invalid(id, "unexpected header statement: " + t);
      }
    });
    if (header.getProfiles().isEmpty()) {
      throw invalid(id, "missing Model.profile");
    }
    return header;
  }

  private static void validateBody(Node model, Graph graph, Map<Node, PropertyInfo> properties) {
    // The full-model writer starts each object at its type statement.
    var typed = new HashSet<Node>();
    graph.stream(Node.ANY, TYPE, Node.ANY).forEach(t -> {
      if (!typed.add(t.getSubject()) || !t.getObject().isURI()) {
        throw invalid(model, "expected a single class IRI for " + t.getSubject());
      }
    });
    graph.stream().forEach(t -> {
      validateStatement(model, t, properties);
      if (!typed.contains(t.getSubject())) {
        throw invalid(model, "missing rdf:type for " + t.getSubject());
      }
    });
  }

  private static void validateStatement(Node model, Triple t, Map<Node, PropertyInfo> properties) {
    var value = t.getObject();
    if (!t.getSubject().isURI() || !t.getPredicate().isURI()
        || !(value.isURI() || value.isLiteral())) {
      throw invalid(model, "anonymous or unsupported value: " + t);
    }
    if (value.isURI()) {
      // Text mapped to xsd:anyURI bypasses the parser's rdf:resource IRI checks on input.
      try {
        var iri = IRIx.create(value.getURI());
        if (iri.isRelative()) {
          throw invalid(model, "relative IRI for " + t.getPredicate() + ": " + value);
        }
        if (!iri.resolve(value.getURI()).str().equals(value.getURI())) {
          throw invalid(model, "IRI changes on resolution for " + t.getPredicate() + ": " + value);
        }
      } catch (IRIException e) {
        throw invalid(model, "invalid IRI for " + t.getPredicate() + ": " + e.getMessage());
      }
      return;
    }
    // The parser emits an empty string for an empty element, regardless of its schema type.
    if (NodeConst.emptyString.equals(value)) {
      return;
    }
    if (value.getLiteralLexicalForm().isEmpty() || !value.getLiteralLanguage().isEmpty()
        || !datatype(properties, t.getPredicate()).equals(value.getLiteralDatatype())
        || XSDDatatype.XSDanyURI.equals(value.getLiteralDatatype())) {
      throw invalid(model, "cannot preserve literal datatype: " + t);
    }
  }

  private static RDFDatatype datatype(Map<Node, PropertyInfo> properties, Node predicate) {
    var info = properties.get(predicate);
    return info == null || info.primitiveType() == null
        ? XSDDatatype.XSDstring : info.primitiveType();
  }

  private CimDatasetGraph complete(LinkedCimDatasetGraph result, CimDatasetGraph base,
      CimDatasetGraph other, Node type) {
    var source = other.getModelHeader();
    var id = source.getModel();
    var header = GraphFactory.createGraphMem();
    var replaced = Set.of(TYPE, CREATED, CimHeaderVocabulary.PREDICATE_SUPERSEDES);
    source.stream().filter(t -> !replaced.contains(t.getPredicate())).forEach(header::add);
    header.add(id, TYPE, type);
    header.add(id, CimHeaderVocabulary.PREDICATE_SUPERSEDES, base.getModelHeader().getModel());
    var properties = registry.getHeaderPropertiesAndDatatypes(source.getCimNamespace());
    header.add(id, CREATED, NodeFactory.createLiteralDT(Instant.now().toString(),
        datatype(properties, CREATED)));
    result.addGraph(type, header);

    var prefixes = result.prefixes();
    prefixes.add("rdf", RDF.uri);
    prefixes.add("cim", source.getCimNamespace());
    prefixes.add("md", CimHeaderVocabulary.NS_MD);
    prefixes.add("dm", CimHeaderVocabulary.NS_DM);
    for (var input : new CimDatasetGraph[] {other, base}) {
      input.prefixes().forEach((prefix, namespace) -> {
        if (!prefixes.getMapping().containsValue(namespace)) {
          String name = prefix;
          for (int i = 1; prefixes.containsPrefix(name); i++) {
            name = (prefix.isEmpty() ? "ns" : prefix) + i;
          }
          prefixes.add(name, namespace);
        }
      });
    }
    result.getGraphs().forEach(g -> g.getPrefixMapping().setNsPrefixes(prefixes.getMapping()));
    return result;
  }

  private static IllegalArgumentException invalid(Node model, String reason) {
    return new IllegalArgumentException("Model " + model + ": " + reason);
  }
}
