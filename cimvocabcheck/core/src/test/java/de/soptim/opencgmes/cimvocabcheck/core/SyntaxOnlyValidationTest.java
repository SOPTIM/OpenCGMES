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

import static org.junit.Assert.*;

import java.util.LinkedHashMap;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.junit.Test;

/**
 * Tests for {@link SparqlValidationApi#checkSyntaxOnly(String)} — the schema-independent fallback
 * used when no schema can be resolved (e.g. an unreachable {@code # [endpoint=...]}).
 */
public class SyntaxOnlyValidationTest {

  @Test
  public void validQueryHasNoAnnotations() {
    var result = SparqlValidationApi.checkSyntaxOnly("SELECT * WHERE { ?s ?p ?o }");
    assertTrue(result.annotations().isEmpty());
  }

  @Test
  public void validUpdateHasNoAnnotations() {
    var result =
        SparqlValidationApi.checkSyntaxOnly(
            "INSERT DATA { <http://ex/a> <http://ex/p> <http://ex/b> }");
    assertTrue(result.annotations().isEmpty());
  }

  @Test
  public void brokenQueryYieldsSingleSyntaxError() {
    var result = SparqlValidationApi.checkSyntaxOnly("SELEECT * WHERE { ?s ?p ?o }");
    assertEquals(1, result.annotations().size());
    assertEquals(SparqlValidationCode.SYNTAX_ERROR, result.annotations().get(0).code());
  }

  @Test
  public void brokenUpdateReportsTheUpdateParserError() {
    var result =
        SparqlValidationApi.checkSyntaxOnly(
            "INSERT { GRAPH <http://ex/g> { <http://ex/a> <http://ex/p> 1 } }");
    assertEquals(1, result.annotations().size());
    var annotation = result.annotations().get(0);
    assertEquals(SparqlValidationCode.SYNTAX_ERROR, annotation.code());
    assertTrue(annotation.message(), annotation.message().contains("\"where\""));
    assertEquals(Integer.valueOf(1), annotation.line());
  }

  @Test
  public void updateErrorWithoutPositionIsReported() {
    var result =
        SparqlValidationApi.checkSyntaxOnly("INSERT { ?s ?p ?o } WHERE { ?s ?p ?o BIND(1 AS ?o) }");
    assertEquals(1, result.annotations().size());
    var annotation = result.annotations().get(0);
    assertTrue(annotation.message(), annotation.message().contains("already in-scope"));
  }

  @Test
  public void brokenQueryReportsTheQueryParserError() {
    var result = SparqlValidationApi.checkSyntaxOnly("SELECT * WHERE { ?s ?p ?o ");
    assertEquals(1, result.annotations().size());
    var annotation = result.annotations().get(0);
    assertFalse(annotation.message(), annotation.message().contains("\"select\""));
  }

  @Test
  public void positionInsideARejectedLiteralOfAnUpdateIsIgnored() {
    assertRejectedLiteralIsReported("INSERT DATA { <urn:s> \"at line 1, column 1.\" <urn:o> }");
  }

  @Test
  public void positionInsideARejectedLiteralOfAQueryIsIgnored() {
    assertRejectedLiteralIsReported("SELECT * {\n  ?s \"at line 1, column 1.\" ?o\n}");
  }

  private static void assertRejectedLiteralIsReported(String text) {
    var result = SparqlValidationApi.checkSyntaxOnly(text);
    assertEquals(1, result.annotations().size());
    String message = result.annotations().get(0).message();
    assertTrue(message, message.startsWith("Encountered \" <STRING_LITERAL2>"));
  }

  @Test
  public void aQueryNestedTooDeeplyForTheParserIsASyntaxErrorNotACrash() {
    int depth = 50_000;
    String query =
        "SELECT * WHERE { ?s ?p ?o FILTER(" + "(".repeat(depth) + "?o" + ")".repeat(depth) + ") }";

    var result = SparqlValidationApi.checkSyntaxOnly(query);

    assertEquals(1, result.annotations().size());
    var annotation = result.annotations().get(0);
    assertEquals(SparqlValidationCode.SYNTAX_ERROR, annotation.code());
    assertTrue(annotation.message(), annotation.message().contains("nested too deeply"));
  }

  @Test
  public void builtInPrefixesAreNotMisreportedAsSyntaxErrors() {
    // cim: is a built-in default prefix; using it without an explicit PREFIX line must not
    // be flagged as a syntax error by the fallback.
    var result = SparqlValidationApi.checkSyntaxOnly("SELECT * WHERE { ?s a cim:ACLineSegment }");
    assertTrue(result.annotations().isEmpty());
  }

  /**
   * The injected PREFIX block must not depend on how the prefix map happens to iterate: the parser
   * reports error positions relative to the injected text, so a varying order would make the
   * position — and the fingerprint a CI report derives from it — differ between runs over identical
   * input.
   */
  @Test
  public void prefixInjectionDoesNotDependOnMapOrder() {
    var oneOrder = new LinkedHashMap<String, String>();
    oneOrder.put("ex", "http://example.org/");
    oneOrder.put("cim", "http://iec.ch/TC57/CIM100#");
    var otherOrder = new LinkedHashMap<String, String>();
    otherOrder.put("cim", "http://iec.ch/TC57/CIM100#");
    otherOrder.put("ex", "http://example.org/");

    String query = "SELECT * WHERE { ?s a cim:ACLineSegment }";
    assertEquals(
        DefaultPrefixes.inject(query, oneOrder).text(),
        DefaultPrefixes.inject(query, otherOrder).text());
  }

  // ---- SHACL syntax-only fallback: schema-independent vocabulary-typo check ----------------

  private static org.apache.jena.graph.Graph turtle(String ttl) {
    var m = ModelFactory.createDefaultModel();
    RDFParser.fromString(ttl, Lang.TURTLE).parse(m);
    return m.getGraph();
  }

  @Test
  public void shaclSyntaxOnlyFlagsMisspelledShaclTerm() {
    // No schema is available (the syntax-only fallback), but a misspelt SHACL term must still
    // be reported — the vocabulary check is schema-independent.
    var g =
        turtle(
            """
            @prefix sh:  <http://www.w3.org/ns/shacl#> .
            @prefix cim: <http://iec.ch/TC57/CIM100#> .
            cim:Switch_open_Shape a sh:NodeShape ;
              sh:taaargetClass cim:Switch ;
              sh:property [ sh:path cim:Switch.open ; sh:datatype <http://www.w3.org/2001/XMLSchema#boolean> ] .
            """);
    var result = SparqlValidationApi.checkShaclSyntaxOnly(g);
    long vocab =
        result.shapeAnnotations().stream()
            .filter(a -> a.code() == SparqlValidationCode.UNKNOWN_VOCABULARY_TERM)
            .count();
    assertEquals("misspelt sh: term should be flagged in the syntax-only fallback", 1, vocab);
  }

  @Test
  public void shaclSyntaxOnlyAcceptsValidShaclTerms() {
    var g =
        turtle(
            """
            @prefix sh:  <http://www.w3.org/ns/shacl#> .
            @prefix cim: <http://iec.ch/TC57/CIM100#> .
            cim:Switch_open_Shape a sh:NodeShape ;
              sh:targetClass cim:Switch ;
              sh:property [ sh:path cim:Switch.open ; sh:datatype <http://www.w3.org/2001/XMLSchema#boolean> ] .
            """);
    var result = SparqlValidationApi.checkShaclSyntaxOnly(g);
    assertTrue("valid SHACL terms must not be flagged", result.shapeAnnotations().isEmpty());
  }
}
