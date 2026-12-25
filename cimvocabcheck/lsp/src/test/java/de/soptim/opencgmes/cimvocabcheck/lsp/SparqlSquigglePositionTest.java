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

package de.soptim.opencgmes.cimvocabcheck.lsp;

import static org.junit.Assert.*;

import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationAnnotation;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationApi;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfsSchemaIndex;
import de.soptim.opencgmes.cimvocabcheck.core.shacl.ShaclValidationResult;
import java.util.List;
import org.apache.jena.graph.Graph;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.sparql.graph.GraphFactory;
import org.eclipse.lsp4j.Diagnostic;
import org.junit.Before;
import org.junit.Test;

/**
 * Verifies that LSP squiggle ranges (line, startCol, endCol) land on the actual bad token for
 * various syntax-error patterns — not on an unrelated PREFIX line or a prior valid statement.
 *
 * <p>Tests cover both standalone SPARQL (.rq/.sparql files) and embedded SPARQL inside SHACL shapes
 * (.ttl files). We call the package-visible conversion helpers directly so that the test does not
 * depend on a running LSP server or language client.
 */
public class SparqlSquigglePositionTest {

  private static final String CIM = "http://iec.ch/TC57/CIM100#";

  private SparqlValidationApi api;

  @Before
  public void setUp() {
    RdfsSchemaIndex index =
        RdfsSchemaIndex.builder()
            .addProfile(
                "http://example.org/EQ/1.0",
                List.of(CIM + "ACLineSegment"),
                List.of(CIM + "IdentifiedObject.name", CIM + "ACLineSegment.r"))
            .build();
    api = new SparqlValidationApi(index);
  }

  // ===========================================================================================
  // findBadKeywordLine unit tests
  // ===========================================================================================

  @Test
  public void findBadKeyword_creeate_foundOnCorrectLine() {
    String text =
        "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n"
            + "PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>\n"
            + "\n"
            + "INSERT DATA {\n"
            + "    <urn:s> <urn:p> <urn:o> .\n"
            + "};\n"
            + "\n"
            + "CREEATE GRAPH <urn:example:result>\n";

    int[] pos = SparqlTextDocumentService.findBadKeywordLine(text);

    assertNotNull("CREEATE must be detected as bad keyword", pos);
    assertEquals("bad keyword on line 7 (0-based)", 7, pos[0]);
    assertEquals("bad keyword at col 0", 0, pos[1]);
  }

  @Test
  public void findBadKeyword_inseeert_foundOnCorrectLine() {
    String text =
        "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n"
            + "\n"
            + "INSEEERT DATA {\n"
            + "    <urn:s> <urn:p> <urn:o> .\n"
            + "}\n";

    int[] pos = SparqlTextDocumentService.findBadKeywordLine(text);

    assertNotNull("INSEEERT must be detected", pos);
    assertEquals("bad keyword on line 2 (0-based)", 2, pos[0]);
    assertEquals("col 0", 0, pos[1]);
  }

  @Test
  public void findBadKeyword_validQuery_returnsNull() {
    String text =
        "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n"
            + "SELECT * WHERE { ?s a cim:ACLineSegment . }\n";

    int[] pos = SparqlTextDocumentService.findBadKeywordLine(text);

    assertNull("No bad keyword in a valid query", pos);
  }

  @Test
  public void findBadKeyword_prefixedName_notFlagged() {
    // "cim:ACLineSegment" starts with lowercase "cim" — must not be flagged as a bad keyword
    String text =
        "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n"
            + "SELECT * WHERE {\n"
            + "    ?s a cim:ACLineSegment .\n"
            + "}\n";

    int[] pos = SparqlTextDocumentService.findBadKeywordLine(text);

    assertNull("Lowercase prefixed names must not be flagged", pos);
  }

  // ===========================================================================================
  // Standalone SPARQL squiggle positions
  // ===========================================================================================

  /** Lexical error: SELEECT → squiggle must cover SELEECT, not a PREFIX line. */
  @Test
  public void sparql_seleect_squiggleOnBadToken() {
    String query =
        "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n"
            + "PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>\n"
            + "\n"
            + "SELEECT * WHERE { ?s a cim:ACLineSegment }\n";

    Diagnostic d = firstSyntaxDiagnostic(query);

    // SELEECT is on line 3 (0-based), starts at col 0, length 7
    assertEquals("squiggle line", 3, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", 0, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", 7, d.getRange().getEnd().getCharacter());
  }

  /** Parse error (first op): INSEEERT → squiggle on INSEEERT, not on a prefix line. */
  @Test
  public void sparql_inseeert_squiggleOnBadToken() {
    String query =
        "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n"
            + "PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>\n"
            + "\n"
            + "INSEEERT DATA {\n"
            + "    <urn:s> a cim:ACLineSegment .\n"
            + "}\n";

    Diagnostic d = firstSyntaxDiagnostic(query);

    // INSEEERT on line 3 (0-based), col 0, length 8
    assertEquals("squiggle line", 3, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", 0, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", 8, d.getRange().getEnd().getCharacter());
  }

  /** Parse error (later op): CREEATE → squiggle on CREEATE, not on INSERT line. */
  @Test
  public void sparql_creeate_squiggleOnBadToken() {
    String query =
        "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n"
            + "PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>\n"
            + "\n"
            + "INSERT DATA {\n"
            + "    <urn:s> a cim:ACLineSegment .\n"
            + "};\n"
            + "\n"
            + "CREEATE GRAPH <urn:example:result>\n";

    Diagnostic d = firstSyntaxDiagnostic(query);

    // CREEATE on line 7 (0-based), col 0, length 7
    assertEquals("squiggle line", 7, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", 0, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", 7, d.getRange().getEnd().getCharacter());
  }

  /** Parse error (later op, complex body): CREEATE after INSERT DATA + DELETE WHERE. */
  @Test
  public void sparql_creeate_complex_squiggleOnBadToken() {
    String query =
        "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n"
            + "PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>\n"
            + "\n"
            + "INSERT DATA {\n"
            + "    <urn:line1> a cim:ACLineSegment ;\n"
            + "                cim:IdentifiedObject.name \"Line 1\" ;\n"
            + "                cim:ACLineSegment.r \"0.01\"^^xsd:float .\n"
            + "};\n"
            + "\n"
            + "DELETE WHERE {\n"
            + "    ?line a cim:ACLineSegment ;\n"
            + "};\n"
            + "\n"
            + "CREEATE GRAPH <urn:example:result>\n";

    Diagnostic d = firstSyntaxDiagnostic(query);

    // CREEATE on line 13 (0-based), col 0, length 7
    assertEquals("squiggle line", 13, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", 0, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", 7, d.getRange().getEnd().getCharacter());
  }

  /** Missing closing brace in an update: squiggle on WHERE, not on the valid INSERT. */
  @Test
  public void sparql_updateMissingBrace_squiggleOnWhere() {
    String query =
        "INSERT { GRAPH <urn:g> { ?s a cim:ACLineSegment }\n"
            + "WHERE { ?s a cim:ACLineSegment }\n";

    Diagnostic d = firstSyntaxDiagnostic(query);

    assertEquals("squiggle line", 1, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", 0, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", 5, d.getRange().getEnd().getCharacter());
  }

  /** Undeclared prefix in a query: squiggle on the prefixed name, not on the first line. */
  @Test
  public void sparql_undeclaredPrefixInQuery_squiggleOnPrefixedName() {
    assertSquiggle("SELECT * WHERE {\n  ?s nope:x ?o\n}\n", 1, 5, 11);
  }

  /** Undeclared prefix in an update: squiggle on the prefixed name, not on the INSERT. */
  @Test
  public void sparql_undeclaredPrefixInUpdate_squiggleOnPrefixedName() {
    assertSquiggle("INSERT { ?s a cim:ACLineSegment }\nWHERE { ?s nope:x ?o }\n", 1, 11, 17);
  }

  /** The squiggle starts at the prefixed name even when no whitespace precedes it. */
  @Test
  public void sparql_undeclaredPrefixAfterBrace_squiggleOnPrefixedName() {
    assertSquiggle("SELECT * WHERE {\n  {nope:x ?p ?o}\n}\n", 1, 3, 9);
  }

  /** A line starting with a declared uppercase prefix is not mistaken for the error. */
  @Test
  public void sparql_undeclaredPrefixAfterUppercasePrefix_squiggleOnPrefixedName() {
    assertSquiggle(
        "PREFIX EX: <urn:ex:>\nSELECT * WHERE {\nEX:a ?p ?o .\n?s nope:x ?o\n}\n", 3, 3, 9);
  }

  // ===========================================================================================
  // Embedded SPARQL squiggle positions (SHACL)
  // ===========================================================================================

  /** Undeclared prefix inside sh:select: squiggle on the prefixed name in the Turtle source. */
  @Test
  public void shacl_undeclaredPrefix_squiggleOnPrefixedName() {
    String turtle =
        "@prefix sh:  <http://www.w3.org/ns/shacl#> .\n"
            + "@prefix cim: <http://iec.ch/TC57/CIM100#> .\n"
            + "@prefix ex:  <http://example.org/shapes#> .\n"
            + "ex:Shape a sh:NodeShape ;\n"
            + "    sh:targetClass cim:ACLineSegment ;\n"
            + "    sh:sparql [\n"
            + "        sh:select \"\"\"\n"
            + "            SELECT $this WHERE {\n"
            + "                {nope:x ?p ?r}\n"
            + "            }\n"
            + "        \"\"\" ;\n"
            + "    ] .\n";

    Diagnostic d = firstEmbeddedSyntaxDiagnostic(turtle);

    assertEquals("squiggle line", 8, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", 17, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", 23, d.getRange().getEnd().getCharacter());
  }

  /** SELEEECT inside sh:select → squiggle on SELEEECT, not on the sh:select line. */
  @Test
  public void shacl_seleeect_squiggleOnBadToken() {
    String turtle =
        "@prefix sh:  <http://www.w3.org/ns/shacl#> .\n"
            + "@prefix cim: <http://iec.ch/TC57/CIM100#> .\n"
            + "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n"
            + "@prefix ex:  <http://example.org/shapes#> .\n"
            + "\n"
            + "ex: sh:declare [ sh:prefix \"cim\" ;\n"
            + "                 sh:namespace \"http://iec.ch/TC57/CIM100#\"^^xsd:anyURI ] .\n"
            + "\n"
            + "ex:Shape a sh:NodeShape ;\n"
            + "    sh:targetClass cim:ACLineSegment ;\n"
            + "    sh:sparql [\n"
            + "        a sh:SPARQLConstraint ;\n"
            + "        sh:prefixes ex: ;\n"
            + "        sh:select \"\"\"\n"
            // line 14 (0-based) = sh:select """
            // line 15 = SELEEECT line
            + "            SELEEECT $this WHERE {\n"
            + "                $this cim:ACLineSegment.r ?r .\n"
            + "            }\n"
            + "        \"\"\" ;\n"
            + "    ] .\n";

    Diagnostic d = firstEmbeddedSyntaxDiagnostic(turtle);

    // SELEEECT is on line 14 (0-based) in the turtle text, col 12, length 8
    assertEquals(
        "squiggle line — must NOT be the sh:select line", 14, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", 12, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", 20, d.getRange().getEnd().getCharacter());
  }

  /** WHEREEE inside sh:select → squiggle on WHEREEE, not on a prior token. */
  @Test
  public void shacl_whereee_squiggleOnBadToken() {
    String turtle =
        "@prefix sh:  <http://www.w3.org/ns/shacl#> .\n"
            + "@prefix cim: <http://iec.ch/TC57/CIM100#> .\n"
            + "@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n"
            + "@prefix ex:  <http://example.org/shapes#> .\n"
            + "\n"
            + "ex: sh:declare [ sh:prefix \"cim\" ;\n"
            + "                 sh:namespace \"http://iec.ch/TC57/CIM100#\"^^xsd:anyURI ] .\n"
            + "\n"
            + "ex:Shape a sh:NodeShape ;\n"
            + "    sh:targetClass cim:ACLineSegment ;\n"
            + "    sh:sparql [\n"
            + "        a sh:SPARQLConstraint ;\n"
            + "        sh:prefixes ex: ;\n"
            + "        sh:select \"\"\"\n"
            // line 14 = sh:select """   line 15 = SELECT … WHEREEE line
            + "            SELECT $this WHEREEE {\n"
            + "                $this cim:ACLineSegment.r ?r .\n"
            + "            }\n"
            + "        \"\"\" ;\n"
            + "    ] .\n";

    Diagnostic d = firstEmbeddedSyntaxDiagnostic(turtle);

    // WHEREEE on line 14 (0-based), col 25, length 7
    assertEquals("squiggle line", 14, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", 25, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", 32, d.getRange().getEnd().getCharacter());
  }

  // ===========================================================================================
  // Helpers
  // ===========================================================================================

  private void assertSquiggle(String query, int line, int startCol, int endCol) {
    Diagnostic d = firstSyntaxDiagnostic(query);

    assertEquals("squiggle line", line, d.getRange().getStart().getLine());
    assertEquals("squiggle start col", startCol, d.getRange().getStart().getCharacter());
    assertEquals("squiggle end col", endCol, d.getRange().getEnd().getCharacter());
  }

  private Diagnostic firstSyntaxDiagnostic(String query) {
    var result = api.validateSparql(query);
    SparqlValidationAnnotation syntaxAnnotation =
        result.annotations().stream()
            .filter(a -> a.term() == null)
            .findFirst()
            .orElseThrow(() -> new AssertionError("No syntax error annotation found"));
    return SparqlTextDocumentService.convertSparqlAnnotation(syntaxAnnotation, query);
  }

  private Diagnostic firstEmbeddedSyntaxDiagnostic(String turtle) {
    Graph g = GraphFactory.createDefaultGraph();
    RDFParser.fromString(turtle, Lang.TURTLE).parse(g);
    ShaclValidationResult result = api.validateShacl(g);

    for (var er : result.embeddedResults()) {
      for (var a : er.result().annotations()) {
        if (a.term() == null) {
          return SparqlTextDocumentService.convertEmbeddedAnnotation(
              a, "select", er.embedded(), turtle);
        }
      }
    }
    throw new AssertionError("No embedded syntax error found");
  }

  // ===========================================================================================
  // syntaxOnlyNotice — first-line ERROR when an endpoint schema can't be resolved
  // ===========================================================================================

  @Test
  public void syntaxOnlyNotice_isErrorOnFirstLine() {
    String text =
        "# [endpoint=http://localhost:3030/test/shacl]\r\n" + "SELECT * WHERE { ?s ?p ?o }";
    Diagnostic d = SparqlTextDocumentService.syntaxOnlyNotice(text);

    assertEquals(org.eclipse.lsp4j.DiagnosticSeverity.Error, d.getSeverity());
    assertEquals("cimvocabcheck", d.getSource());
    assertEquals("starts on first line", 0, d.getRange().getStart().getLine());
    assertEquals("ends on first line", 0, d.getRange().getEnd().getLine());
    // Range spans the first line's content, excluding the trailing CR.
    assertEquals(45, d.getRange().getEnd().getCharacter());
    assertTrue(d.getMessage().getLeft().toLowerCase().contains("only syntax"));
  }

  @Test
  public void syntaxOnlyNotice_singleLineInput() {
    Diagnostic d = SparqlTextDocumentService.syntaxOnlyNotice("ASK {}");
    assertEquals(0, d.getRange().getStart().getLine());
    assertEquals(6, d.getRange().getEnd().getCharacter());
  }
}
