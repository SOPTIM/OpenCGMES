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

package de.soptim.opencgmes.cimvocabcheck.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfsSchemaIndex;
import java.util.List;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.junit.Test;

/**
 * Covers {@link CgmesSchemaLoader#indexFromGraphs} — building a schema index from in-memory graphs,
 * as used when loading a CGMES schema from a SPARQL endpoint's named graphs.
 */
public class IndexFromGraphsTest {

  private static final String CIM100 = "http://iec.ch/TC57/CIM100#";

  /**
   * A minimal CIM 17 profile graph WITHOUT a {@code cim} namespace prefix — exactly what a graph
   * fetched over SPARQL looks like. Profile detection is prefix-based, so this only wraps if {@code
   * indexFromGraphs} re-asserts the prefix from the CIM100 IRIs.
   */
  private static Graph profileGraphWithoutCimPrefix() {
    String ttl =
        """
        @prefix owl:  <http://www.w3.org/2002/07/owl#> .
        @prefix dcat: <http://www.w3.org/ns/dcat#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

        <http://iec.ch/TC57/CIM100/EquipmentCore> a owl:Ontology ;
            owl:versionIRI <http://iec.ch/TC57/CIM100/EquipmentCore/1.0> ;
            dcat:keyword "EQ" .

        <http://iec.ch/TC57/CIM100#ACLineSegment> a rdfs:Class .
        """;
    Model m = ModelFactory.createDefaultModel();
    RDFParser.fromString(ttl, Lang.TURTLE).parse(m);
    Graph g = m.getGraph();
    // Precondition: the graph genuinely lacks a cim prefix (the situation we must recover from).
    assertTrue(
        "test graph must not declare a cim prefix",
        g.getPrefixMapping().getNsPrefixURI("cim") == null);
    return g;
  }

  private static Graph instanceDataGraph() {
    String ttl =
        """
        <http://example.org/inst1> a <http://iec.ch/TC57/CIM100#ACLineSegment> .
        <http://example.org/inst1> <http://iec.ch/TC57/CIM100#IdentifiedObject.name> "L1" .
        """;
    Model m = ModelFactory.createDefaultModel();
    RDFParser.fromString(ttl, Lang.TURTLE).parse(m);
    return m.getGraph();
  }

  @Test
  public void buildsIndexFromPrefixlessProfileGraph() throws Exception {
    RdfsSchemaIndex index =
        CgmesSchemaLoader.indexFromGraphs(List.of(profileGraphWithoutCimPrefix()));

    assertFalse(
        "ACLineSegment class should be in the index",
        index.findClass(NodeFactory.createURI(CIM100 + "ACLineSegment")).isEmpty());
  }

  @Test
  public void skipsNonProfileGraphsButLoadsProfiles() throws Exception {
    // A mix of instance data (not a profile) and a real profile graph.
    RdfsSchemaIndex index =
        CgmesSchemaLoader.indexFromGraphs(
            List.of(instanceDataGraph(), profileGraphWithoutCimPrefix()));

    assertFalse(index.findClass(NodeFactory.createURI(CIM100 + "ACLineSegment")).isEmpty());
  }

  @Test
  public void failsWhenNoGraphIsAProfile() {
    try {
      CgmesSchemaLoader.indexFromGraphs(List.of(instanceDataGraph()));
      fail("expected SchemaLoadException when no profile graph is present");
    } catch (CgmesSchemaLoader.SchemaLoadException expected) {
      // success
    }
  }

  @Test
  public void failsOnEmptyInput() {
    try {
      CgmesSchemaLoader.indexFromGraphs(List.of());
      fail("expected SchemaLoadException for empty graph list");
    } catch (CgmesSchemaLoader.SchemaLoadException expected) {
      // success
    }
  }

  /**
   * A graph that already declares a {@code cim} prefix pointing at a namespace with no registered
   * {@link de.soptim.opencgmes.cimxml.graph.CimNamespaceFactoryRegistry} entry — the situation this
   * loader cannot recover from without the namespace being registered (e.g. via the {@code
   * cimNamespaces} config setting), unlike a prefix-less graph using one of the well-known
   * namespaces.
   */
  private static Graph graphWithUnregisteredCimPrefix() {
    Graph g = instanceDataGraph();
    g.getPrefixMapping().setNsPrefix("cim", "https://vendor.example.org/unregistered-cim#");
    return g;
  }

  @Test
  public void reportsUnrecognizedNamespaceDistinctlyFromNoCimData() {
    try {
      CgmesSchemaLoader.indexFromGraphs(List.of(graphWithUnregisteredCimPrefix()));
      fail("expected SchemaLoadException when the only cim namespace is unregistered");
    } catch (CgmesSchemaLoader.SchemaLoadException e) {
      assertTrue(
          "message should name the unregistered namespace",
          e.getMessage().contains("https://vendor.example.org/unregistered-cim#"));
      assertEquals(SchemaLoadCode.UNRECOGNIZED_CIM_NAMESPACE, e.code().orElseThrow());
    }
  }

  private static final String MD = "http://iec.ch/TC57/61970-552/ModelDescription/1#";

  /**
   * A minimal CIM 17 file header profile as CGMES 3.0 ships it: classes in the 61970-552 {@code md}
   * namespace, belonging to {@code cim:Package_FileHeaderProfile}, and an ontology only if {@code
   * ontology} is not empty.
   */
  private static Graph headerProfileGraph(String ontology) {
    String ttl =
        """
        @prefix cim:  <http://iec.ch/TC57/CIM100#> .
        @prefix cims: <http://iec.ch/TC57/1999/rdf-schema-extensions-19990926#> .
        @prefix md:   <http://iec.ch/TC57/61970-552/ModelDescription/1#> .
        @prefix owl:  <http://www.w3.org/2002/07/owl#> .
        @prefix rdf:  <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

        cim:Package_FileHeaderProfile a cims:ClassCategory .
        md:FullModel a rdfs:Class ; cims:belongsToCategory cim:Package_FileHeaderProfile .
        md:Model.description a rdf:Property ; rdfs:domain md:FullModel .
        """
            + ontology;
    Model m = ModelFactory.createDefaultModel();
    RDFParser.fromString(ttl, Lang.TURTLE).parse(m);
    return m.getGraph();
  }

  @Test
  public void indexFromGraphs_headerProfile_indexesItsTerms() throws Exception {
    RdfsSchemaIndex index =
        CgmesSchemaLoader.indexFromGraphs(
            List.of(profileGraphWithoutCimPrefix(), headerProfileGraph("")));

    assertFalse(
        "md:FullModel should be in the index",
        index.findClass(NodeFactory.createURI(MD + "FullModel")).isEmpty());
    assertFalse(
        "md:Model.description should be in the index",
        index.findProperty(NodeFactory.createURI(MD + "Model.description")).isEmpty());
  }

  @Test
  public void validateShacl_headerShapesAgainstAllProfiles_reportNoUnknownTerms() throws Exception {
    RdfsSchemaIndex index =
        CgmesSchemaLoader.indexFromGraphs(
            List.of(profileGraphWithoutCimPrefix(), headerProfileGraph("")));
    String shapes =
        """
        @prefix md: <http://iec.ch/TC57/61970-552/ModelDescription/1#> .
        @prefix sh: <http://www.w3.org/ns/shacl#> .

        <http://example.org/FullModelShape> a sh:NodeShape ;
            sh:targetClass md:FullModel ;
            sh:property [ sh:path md:Model.description ; sh:maxCount 1 ] .
        """;
    Model m = ModelFactory.createDefaultModel();
    RDFParser.fromString(shapes, Lang.TURTLE).parse(m);

    var result = new SparqlValidationApi(index).validateShacl(m.getGraph(), index.getAllProfiles());

    var unknown =
        result.shapeAnnotations().stream()
            .filter(
                a ->
                    a.code() == SparqlValidationCode.UNKNOWN_CLASS
                        || a.code() == SparqlValidationCode.UNKNOWN_PROPERTY)
            .toList();
    assertTrue("header terms must be known; got: " + unknown, unknown.isEmpty());
  }

  @Test
  public void indexFromGraphs_headerProfile_isKeyedByItsVersionIriOrElseItsPackage()
      throws Exception {
    String versionIri = "http://iec.ch/TC57/61970-552/ModelDescription/1";
    RdfsSchemaIndex withVersionIri =
        CgmesSchemaLoader.indexFromGraphs(
            List.of(
                headerProfileGraph(
                    "<http://example.org/Header> a owl:Ontology ; owl:versionIRI <"
                        + versionIri
                        + "> .")));
    RdfsSchemaIndex withoutVersionIri =
        CgmesSchemaLoader.indexFromGraphs(List.of(headerProfileGraph("")));

    assertEquals(List.of(VersionIri.of(versionIri)), withVersionIri.getAllProfiles());
    assertEquals(
        List.of(VersionIri.of(CIM100 + "Package_FileHeaderProfile")),
        withoutVersionIri.getAllProfiles());
  }

  @Test
  public void plainNonCimDataYieldsNoCimProfilesFoundCode() {
    try {
      CgmesSchemaLoader.indexFromGraphs(List.of(instanceDataGraph()));
      fail("expected SchemaLoadException when no graph is a profile");
    } catch (CgmesSchemaLoader.SchemaLoadException e) {
      assertEquals(SchemaLoadCode.NO_CIM_PROFILES_FOUND, e.code().orElseThrow());
    }
  }
}
