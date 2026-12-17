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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticRelatedInformation;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Covers validation of documents that use query templates: the validator checks the expanded query,
 * and its findings — and the directives that cannot be expanded — are reported on the text the user
 * wrote.
 */
public class TemplatedValidationTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static final String CIM16 = "http://iec.ch/TC57/2013/CIM-schema-cim16#";
  private static final long TIMEOUT_MS = 10_000;

  /** Minimal CIM 16 RDFS that passes profile detection, plus one real class declaration. */
  private static final String SCHEMA_RDF =
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
               xmlns:cims="http://iec.ch/TC57/1999/rdf-schema-extensions-19990926#"
               xmlns:rdfs="http://www.w3.org/2000/01/rdf-schema#"
               xmlns:cim="http://iec.ch/TC57/2013/CIM-schema-cim16#">
        <rdf:Description rdf:about="http://entsoe.eu/TestExt#TestVersion.shortName">
          <rdfs:domain rdf:resource="http://entsoe.eu/TestExt#TestVersion"/>
          <cims:isFixed rdf:datatype="http://www.w3.org/2001/XMLSchema#string">TST</cims:isFixed>
        </rdf:Description>
        <rdf:Description rdf:about="http://entsoe.eu/TestExt#TestVersion.entsoeURI">
          <rdfs:domain rdf:resource="http://entsoe.eu/TestExt#TestVersion"/>
          <cims:isFixed rdf:datatype="http://www.w3.org/2001/XMLSchema#string">http://example.org/TestProfile/1</cims:isFixed>
        </rdf:Description>
        <rdfs:Class rdf:about="http://iec.ch/TC57/2013/CIM-schema-cim16#TestClass">
          <rdfs:label>TestClass</rdfs:label>
        </rdfs:Class>
      </rdf:RDF>
      """;

  private final List<PublishDiagnosticsParams> published = new CopyOnWriteArrayList<>();

  private Path root;
  private SchemaManager schemaManager;
  private SparqlTextDocumentService service;

  @Before
  public void setUp() throws Exception {
    root = tmp.getRoot().toPath();
    write("templates/Namespaces.sparql", "PREFIX cim: <" + CIM16 + ">\n");
  }

  @After
  public void tearDown() {
    if (service != null) {
      service.shutdown();
    }
    if (schemaManager != null) {
      schemaManager.shutdown();
    }
  }

  @Test
  public void aQueryWhoseTemplatesExpandCleanlyHasNoDiagnostics() throws Exception {
    configure(false);
    write("templates/Where.sparql", "OPTIONAL { ?subject cim:TestClass.name ?name . }\n");
    String uri =
        open(
            "queries/q.sparql",
            """
            {{include:templates/Namespaces.sparql}}
            SELECT ?m ?name WHERE {
              GRAPH {{graph:example}} {
                ?m a cim:TestClass .
                {{include:templates/Where.sparql|?subject=?m}}
              }
            }
            """);

    assertEquals(List.of(), awaitDiagnostics(uri));
  }

  @Test
  public void aDirectiveThatCannotBeExpandedIsATemplateErrorOnTheDirective() throws Exception {
    configure(false);
    String text = "ASK {\n  GRAPH {{graph:unknown}} { {{include:templates/Missing.sparql}} }\n}";
    String uri = open("queries/q.sparql", text);

    List<Diagnostic> diagnostics = awaitDiagnostics(uri);

    assertEquals(diagnostics.toString(), 2, diagnostics.size());
    assertTrue(
        diagnostics.stream()
            .allMatch(d -> TemplatedDocument.TEMPLATE_ERROR.equals(d.getCode().getLeft())));
    assertEquals("{{graph:unknown}}", textAt(text, diagnostics.get(0).getRange()));
    assertEquals(
        "{{include:templates/Missing.sparql}}", textAt(text, diagnostics.get(1).getRange()));
  }

  @Test
  public void aSyntaxErrorInATemplateIsReportedOnTheIncludeAndPointsIntoTheTemplate()
      throws Exception {
    configure(false);
    write("templates/Broken.sparql", "?s ?p ?o .\nOPTINAL { ?s ?p ?x }");
    String text = "SELECT * WHERE {\n  {{include:templates/Broken.sparql}}\n}";
    String uri = open("queries/q.sparql", text);

    List<Diagnostic> diagnostics = awaitDiagnostics(uri);

    assertEquals(diagnostics.toString(), 1, diagnostics.size());
    Diagnostic d = diagnostics.get(0);
    assertEquals("{{include:templates/Broken.sparql}}", textAt(text, d.getRange()));
    assertTrue(
        d.getMessage().getLeft(),
        d.getMessage().getLeft().contains("[in template templates/Broken.sparql:2:"));
    DiagnosticRelatedInformation related = d.getRelatedInformation().get(0);
    assertEquals(
        root.resolve("templates/Broken.sparql").toUri().toString(), related.getLocation().getUri());
    assertEquals(1, related.getLocation().getRange().getStart().getLine());
  }

  @Test
  public void aSchemaFindingInATemplateIsReportedOnTheInclude() throws Exception {
    configure(true);
    write("templates/Typed.sparql", "?subject a cim:NoSuchClass .");
    String text =
        "{{include:templates/Namespaces.sparql}}\n"
            + "SELECT * WHERE {\n"
            + "  ?m a cim:TestClass .\n"
            + "  {{include:templates/Typed.sparql|?subject=?m}}\n"
            + "}";
    String uri = open("queries/q.sparql", text);

    awaitTrue("the unknown class", () -> mentions(uri, "NoSuchClass"));
    Diagnostic d =
        lastDiagnostics(uri).stream()
            .filter(x -> x.getMessage().getLeft().contains("NoSuchClass"))
            .findFirst()
            .orElseThrow();
    assertEquals("UNKNOWN_CLASS", d.getCode().getLeft());
    assertEquals("{{include:templates/Typed.sparql|?subject=?m}}", textAt(text, d.getRange()));
  }

  @Test
  public void findingsWithoutAPositionAreNotBlamedOnTheFirstInclude() throws Exception {
    Files.writeString(root.resolve("schema.rdf"), SCHEMA_RDF);
    Files.writeString(
        root.resolve("opencgmes.jsonc"),
        """
        {
          "cimvocabcheck": {
            "schemas": ["schema.rdf"],
            "namedGraphs": { "http://example.org/graphs/OTHER": ["http://example.org/TestProfile/1"] },
            "templates": { "graphs": { "example": "http://example.org/graphs/EQ" } }
          }
        }
        """);
    startServer();
    write("templates/Any.sparql", "OPTIONAL { ?subject ?predicate ?value . }");
    String text =
        "{{include:templates/Namespaces.sparql}}\r\n"
            + "\r\n"
            + "# Read the model\r\n"
            + "SELECT * WHERE {\r\n"
            + "  GRAPH {{graph:example}} {\r\n"
            + "    ?m a cim:TestClass .\r\n"
            + "    {{include:templates/Any.sparql|?subject=?m}}\r\n"
            + "  }\r\n"
            + "}\r\n";
    String uri = open("queries/q.sparql", text);

    awaitTrue("the graph finding", () -> mentions(uri, "is used but no schema profiles"));
    List<Diagnostic> diagnostics = lastDiagnostics(uri);
    Diagnostic graph = withCode(diagnostics, "GRAPH_NOT_CONFIGURED");
    assertEquals("{{graph:example}}", textAt(text.replace("\r\n", "\n"), graph.getRange()));
    assertTrue(graph.getRelatedInformation() == null);
    Diagnostic dynamic = withCode(diagnostics, "UNSUPPORTED_DYNAMIC_PROPERTY");
    assertEquals("SELECT", textAt(text.replace("\r\n", "\n"), dynamic.getRange()));
    assertTrue(
        dynamic.getMessage().getLeft(), !dynamic.getMessage().getLeft().contains("in template"));
  }

  @Test
  public void hoverResolvesPrefixesDeclaredInAnIncludedTemplate() throws Exception {
    configure(true);
    String text = "{{include:templates/Namespaces.sparql}}\nSELECT * WHERE { ?m a cim:TestClass }";
    String uri = open("queries/q.sparql", text);
    awaitTrue("the schema", () -> lastDiagnostics(uri) != null && hover(uri, text) != null);

    Hover hover = hover(uri, text);

    assertTrue(hover.getContents().getRight().getValue().contains("TestClass"));
  }

  @Test
  public void aTemplateFragmentIsValidatedOnItsOwnWhenTemplatesAreConfigured() throws Exception {
    configure(true);
    String text = "OPTIONAL { ?subject a cim:NoSuchClass . }";
    write("templates/Fragment.sparql", text);
    String uri = open("templates/Fragment.sparql", text);

    awaitTrue("the unknown class", () -> mentions(uri, "NoSuchClass"));
    List<Diagnostic> diagnostics = lastDiagnostics(uri);
    assertEquals(diagnostics.toString(), 1, diagnostics.size());
    assertEquals("cim:NoSuchClass", textAt(text, diagnostics.get(0).getRange()));
  }

  @Test
  public void withoutATemplatesBlockAFragmentStaysASyntaxError() throws Exception {
    Files.writeString(root.resolve("opencgmes.jsonc"), "{ \"cimvocabcheck\": {} }");
    startServer();
    String uri = open("templates/Fragment.sparql", "OPTIONAL { ?s ?p ?o }");

    List<Diagnostic> diagnostics = awaitDiagnostics(uri);

    assertEquals(1, diagnostics.size());
    assertEquals("SYNTAX_ERROR", diagnostics.get(0).getCode().getLeft());
  }

  // ---- helpers --------------------------------------------------------------------------------

  /** Writes the config (with or without a schema) and starts the server. */
  private void configure(boolean withSchema) throws Exception {
    String schema = "";
    if (withSchema) {
      Files.writeString(root.resolve("schema.rdf"), SCHEMA_RDF);
      schema = "\"schemas\": [\"schema.rdf\"],";
    }
    Files.writeString(
        root.resolve("opencgmes.jsonc"),
        """
        {
          "cimvocabcheck": {
            %s
            "templates": { "root": ".", "graphs": { "example": "http://example.org/graphs/EQ" } }
          }
        }
        """
            .formatted(schema));
    startServer();
  }

  private void startServer() {
    schemaManager = new SchemaManager();
    service = new SparqlTextDocumentService(schemaManager, new NotebookDefaults());
    LanguageClient client = recordingClient();
    schemaManager.setClient(client);
    service.setClient(client);
  }

  private void write(String relative, String content) throws Exception {
    Path file = root.resolve(relative);
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
  }

  private String open(String relative, String text) throws Exception {
    Path file = root.resolve(relative);
    Files.createDirectories(file.getParent());
    String uri = file.toUri().toString();
    service.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, "sparql", 1, text)));
    return uri;
  }

  private Hover hover(String uri, String text) {
    String[] lines = text.split("\n");
    Position at = new Position(1, lines[1].indexOf("TestClass"));
    try {
      return service.hover(new HoverParams(new TextDocumentIdentifier(uri), at)).get();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static String textAt(String text, Range range) {
    String[] lines = text.split("\n", -1);
    int start = offset(lines, range.getStart());
    int end = offset(lines, range.getEnd());
    return text.substring(start, end);
  }

  private static int offset(String[] lines, Position position) {
    int offset = 0;
    for (int i = 0; i < position.getLine(); i++) {
      offset += lines[i].length() + 1;
    }
    return offset + position.getCharacter();
  }

  private List<Diagnostic> awaitDiagnostics(String uri) throws Exception {
    awaitTrue("a publish for " + uri, () -> lastDiagnostics(uri) != null);
    return lastDiagnostics(uri);
  }

  private List<Diagnostic> lastDiagnostics(String uri) {
    return published.stream()
        .filter(p -> p.getUri().equals(uri))
        .reduce((first, second) -> second)
        .map(PublishDiagnosticsParams::getDiagnostics)
        .orElse(null);
  }

  private static Diagnostic withCode(List<Diagnostic> diagnostics, String code) {
    return diagnostics.stream()
        .filter(d -> code.equals(d.getCode().getLeft()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + code + " in " + diagnostics));
  }

  private boolean mentions(String uri, String term) {
    List<Diagnostic> diagnostics = lastDiagnostics(uri);
    return diagnostics != null
        && diagnostics.stream().anyMatch(d -> d.getMessage().getLeft().contains(term));
  }

  private static void awaitTrue(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000L;
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Timed out waiting for " + what);
  }

  private LanguageClient recordingClient() {
    return new LanguageClient() {
      @Override
      public void telemetryEvent(Object object) {}

      @Override
      public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
        published.add(diagnostics);
      }

      @Override
      public void showMessage(MessageParams messageParams) {}

      @Override
      public CompletableFuture<MessageActionItem> showMessageRequest(
          ShowMessageRequestParams requestParams) {
        return CompletableFuture.completedFuture(null);
      }

      @Override
      public void logMessage(MessageParams message) {}
    };
  }
}
