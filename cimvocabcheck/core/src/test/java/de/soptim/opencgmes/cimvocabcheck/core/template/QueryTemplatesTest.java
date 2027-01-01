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

package de.soptim.opencgmes.cimvocabcheck.core.template;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import de.soptim.opencgmes.cimvocabcheck.core.config.TemplatesConfig;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Covers {@link QueryTemplates}: directive expansion, problems, and the source map. */
public class QueryTemplatesTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  // ---- directives -----------------------------------------------------------------------------

  @Test
  public void textWithoutDirectivesIsReturnedUnchanged() {
    String text = "SELECT * WHERE { { ?s ?p ?o } UNION { ?o ?p ?s } }";

    TemplateExpansion expansion = templates().expand(text);

    assertFalse(expansion.expanded());
    assertFalse(expansion.changed());
    assertEquals(text, expansion.text());
    assertEquals(new SourceRange(17, 19, null), expansion.toSource(17, 19));
  }

  @Test
  public void directivesInCommentsStringsAndIrisAreNotExpanded() {
    String text =
        "# {{include:missing.sparql}}\n"
            + "SELECT * WHERE { ?s ?p \"{{graph:x}}\" . ?s ?p '{{graph:y}}' }";

    assertFalse(QueryTemplates.containsDirective(text));
    assertEquals(text, templates().expand(text).text());
  }

  @Test
  public void includeIsReplacedByTheTemplateAndItsParameterRenamesTheVariable() throws IOException {
    write("templates/Where.sparql", "OPTIONAL { ?subject cim:Thing.name ?name . }\n");

    TemplateExpansion expansion =
        templates()
            .expand(
                "SELECT * WHERE {\n"
                    + "  ?machine a cim:Machine .\n"
                    + "  {{include:templates/Where.sparql|?subject=?machine}}\n"
                    + "}");

    assertTrue(expansion.problems().isEmpty());
    assertEquals(
        "SELECT * WHERE {\n"
            + "  ?machine a cim:Machine .\n"
            + "  OPTIONAL { ?machine cim:Thing.name ?name . }\n"
            + "}",
        expansion.text());
  }

  @Test
  public void parametersRenameWholeVariablesOnlyAndNotInsideCommentsOrStrings() throws IOException {
    write(
        "t.sparql",
        "# ?subject is the machine\n"
            + "?subject rdfs:label \"?subject\" ; cim:x ?subjectName ; cim:y $subject .");

    String expanded = templates().expand("{{include:t.sparql|?subject=?m}}").text();

    assertEquals(
        "# ?subject is the machine\n?m rdfs:label \"?subject\" ; cim:x ?subjectName ; cim:y ?m .",
        expanded);
  }

  @Test
  public void parametersRenameVariablesAfterEscapedCharacters() throws IOException {
    write(
        "t.sparql",
        "ex:\\#_1 cim:p ?subject .\n"
            + "ex:o\\'b cim:p ?subject .\n"
            + "ex:is\\?subject cim:p ?subject .\n"
            + "<http://example.org/m#\\u00E4> cim:p ?subject .");

    assertEquals(
        "ex:\\#_1 cim:p ?m .\n"
            + "ex:o\\'b cim:p ?m .\n"
            + "ex:is\\?subject cim:p ?m .\n"
            + "<http://example.org/m#\\u00E4> cim:p ?m .",
        templates().expand("{{include:t.sparql|?subject=?m}}").text());
  }

  @Test
  public void parametersAreSubstitutedSimultaneously() throws IOException {
    write("t.sparql", "?a cim:p ?b .");

    assertEquals("?b cim:p ?a .", templates().expand("{{include:t.sparql|?a=?b|?b=?a}}").text());
  }

  @Test
  public void parameterValueMayBeAnIri() throws IOException {
    write("t.sparql", "?subject cim:p ?o .");

    assertEquals(
        "<http://example.org/m'1> cim:p ?o .",
        templates().expand("{{include:t.sparql|?subject=<http://example.org/m'1>}}").text());
  }

  @Test
  public void parameterValueMayBeALiteralWithBracesAndPipes() throws IOException {
    write("it's/t.sparql", "?s cim:p ?a , ?b .");
    String include = "{{include:it's/t.sparql|?a=\"{x}}|?b=\\\"y\\\"\" | ?b='|{{\"'}}";

    assertTrue(QueryTemplates.containsDirective(include));
    TemplateExpansion expansion = templates().expand("ASK { " + include + " }");

    assertTrue(expansion.problems().isEmpty());
    assertEquals("ASK { ?s cim:p \"{x}}|?b=\\\"y\\\"\" , '|{{\"' . }", expansion.text());
  }

  @Test
  public void nestedTemplatesInheritTheRenamingOfTheTemplateThatIncludesThem() throws IOException {
    write(
        "RotatingMachine.sparql",
        "?subject cim:RotatingMachine.ratedS ?ratedS .\n"
            + "{{include:IdentifiedObject.sparql}}\n"
            + "{{include:Named.sparql|?thing=?subject}}\n");
    write("IdentifiedObject.sparql", "?subject cim:IdentifiedObject.mRID ?mRID .");
    write("Named.sparql", "?thing cim:IdentifiedObject.name ?name .");

    String expanded = templates().expand("{{include:RotatingMachine.sparql|?subject=?sm}}").text();

    assertEquals(
        "?sm cim:RotatingMachine.ratedS ?ratedS .\n"
            + "?sm cim:IdentifiedObject.mRID ?mRID .\n"
            + "?sm cim:IdentifiedObject.name ?name .",
        expanded);
  }

  @Test
  public void includedLinesAreIndentedLikeTheDirective() throws IOException {
    write("t.sparql", "?s cim:a ?a .\n\n?s cim:b ?b .\n");

    String expanded = templates().expand("{\n    {{include:t.sparql}}\n}").text();

    assertEquals("{\n    ?s cim:a ?a .\n\n    ?s cim:b ?b .\n}", expanded);
  }

  @Test
  public void aTemplateEndingInACommentDoesNotSwallowTheRestOfTheLine() throws IOException {
    write("t.sparql", "?s ?p ?o . # trailing comment");

    String expanded = templates().expand("ASK { {{include:t.sparql}} }").text();

    assertEquals("ASK { ?s ?p ?o . # trailing comment\n }", expanded);
    assertNotNull(QueryFactory.create(expanded));
  }

  @Test
  public void graphPlaceholdersAreReplacedByTheMappedGraph() {
    QueryTemplates templates =
        new QueryTemplates(
            tmp.getRoot().toPath(),
            Map.of("eq", "http://example.org/graphs/EQ", "any", "?g", "tp", "<urn:tp>"),
            true);

    String expanded =
        templates
            .expand(
                "SELECT * { GRAPH {{graph:eq}} {} GRAPH {{ graph : any }} {} GRAPH {{graph:tp}} {}"
                    + " }")
            .text();

    assertEquals(
        "SELECT * { GRAPH <http://example.org/graphs/EQ> {} GRAPH ?g {} GRAPH <urn:tp> {} }",
        expanded);
  }

  // ---- problems -------------------------------------------------------------------------------

  @Test
  public void unknownGraphPlaceholderIsAProblemAndExpandsToAPlaceholderIri() {
    String text = "SELECT * { GRAPH {{graph:nope}} { ?s ?p ?o } }";

    TemplateExpansion expansion = templates().expand(text);

    assertEquals(1, expansion.problems().size());
    TemplateProblem problem = expansion.problems().get(0);
    assertEquals("{{graph:nope}}", text.substring(problem.start(), problem.end()));
    assertTrue(problem.message(), problem.message().contains("'nope'"));
    assertTrue(expansion.text().contains("<" + QueryTemplates.UNMAPPED_GRAPH + "nope>"));
    assertNotNull("the rest of the query must still parse", QueryFactory.create(expansion.text()));
  }

  @Test
  public void missingTemplateIsAProblemAtItsDirective() {
    String text = "ASK {\n  {{include:templates/Missing.sparql|?subject=?x}}\n}";

    TemplateExpansion expansion = templates().expand(text);

    assertEquals(1, expansion.problems().size());
    TemplateProblem problem = expansion.problems().get(0);
    assertEquals(
        "{{include:templates/Missing.sparql|?subject=?x}}",
        text.substring(problem.start(), problem.end()));
    assertTrue(problem.message(), problem.message().startsWith("Template not found"));
    assertEquals("ASK {\n  \n}", expansion.text());
  }

  @Test
  public void aProblemInsideATemplateIsReportedAtTheTopLevelDirectiveAndNamesTheTemplate()
      throws IOException {
    write("a.sparql", "?s ?p ?o .\n{{include:b.sparql}}");
    write("b.sparql", "{{include:a.sparql}}");
    String text = "ASK { {{include:a.sparql}} }";

    TemplateExpansion expansion = templates().expand(text);

    assertEquals(1, expansion.problems().size());
    TemplateProblem problem = expansion.problems().get(0);
    assertEquals("{{include:a.sparql}}", text.substring(problem.start(), problem.end()));
    assertTrue(problem.message(), problem.message().contains("cycle: a.sparql → b.sparql"));
    assertTrue(problem.message(), problem.message().endsWith("(in b.sparql, line 1)"));
  }

  @Test(timeout = 20_000)
  public void templatesThatDoubleWithEveryLevelAreAProblem() throws IOException {
    for (int i = 0; i < 30; i++) {
      String next = "{{include:t" + (i + 1) + ".sparql}}";
      write("t" + i + ".sparql", next + next);
    }
    write("t30.sparql", "?s ?p ?o .");

    TemplateExpansion expansion = templates().expand("ASK { {{include:t0.sparql}} }");

    assertEquals(1, expansion.problems().size());
    assertTrue(expansion.problems().get(0).message().contains("too much text"));
  }

  @Test
  public void substitutedTextCountsTowardsTheLimit() throws IOException {
    write("t.sparql", "?a cim:p ?b .\n".repeat(1_000));
    String value = "<urn:" + "x".repeat(QueryTemplates.MAX_LENGTH / 1_000) + ">";
    String include = "{{include:t.sparql|?a=" + value + "}}";

    TemplateExpansion expansion = templates().expand("ASK { " + include + " }");

    assertTrue(expansion.text().length() <= QueryTemplates.MAX_LENGTH);
    assertEquals(1, expansion.problems().size());
    TemplateProblem problem = expansion.problems().get(0);
    assertTrue(problem.message(), problem.message().contains("too much text"));
    assertEquals(6, problem.start());
    assertEquals(6 + include.length(), problem.end());
  }

  @Test
  public void aTemplateThatIsNoFileOrTooLargeIsAProblem() throws IOException {
    write("templates/large.sparql", " ".repeat(QueryTemplates.MAX_LENGTH + 1));

    TemplateExpansion expansion =
        templates().expand("{{include:templates}} {{include:templates/large.sparql}}");

    assertEquals(2, expansion.problems().size());
    assertTrue(expansion.problems().get(0).message().endsWith("not a file"));
    assertTrue(expansion.problems().get(1).message().endsWith("too large"));
  }

  @Test
  public void malformedParameterIsAProblem() throws IOException {
    write("t.sparql", "?s ?p ?o .");

    TemplateExpansion expansion = templates().expand("ASK { {{include:t.sparql|subject}} }");

    assertEquals(1, expansion.problems().size());
    assertTrue(expansion.problems().get(0).message().contains("expected ?name=value"));
  }

  @Test
  public void withoutARootEveryIncludeIsAProblem() {
    TemplateExpansion expansion =
        new QueryTemplates(null, Map.of(), false).expand("ASK { {{include:t.sparql}} }");

    assertEquals(1, expansion.problems().size());
  }

  // ---- source map -----------------------------------------------------------------------------

  @Test
  public void documentTextMapsExactlyAndIncludedTextMapsToTheDirective() throws IOException {
    write("t.sparql", "?s cim:A.a ?a .\n?s cim:B.b ?b .");
    String text = "SELECT * WHERE {\n  {{include:t.sparql}}\n  ?s cim:C.c ?c .\n}";
    TemplateExpansion expansion = templates().expand(text);
    String expanded = expansion.text();

    int ownTerm = expanded.indexOf("cim:C.c");
    SourceRange own = expansion.toSource(ownTerm, ownTerm + 7);
    assertEquals("cim:C.c", text.substring(own.start(), own.end()));
    assertNull(own.origin());

    int includedTerm = expanded.indexOf("cim:B.b");
    SourceRange included = expansion.toSource(includedTerm, includedTerm + 7);
    assertEquals("{{include:t.sparql}}", text.substring(included.start(), included.end()));
    assertEquals("t.sparql", included.origin().template());
    assertEquals(2, included.origin().line());
    assertEquals(4, included.origin().column());
  }

  @Test
  public void aSubstitutedVariableMapsToItsTokenInTheTemplate() throws IOException {
    write("t.sparql", "OPTIONAL {\n  ?subject cim:p ?o .\n}");
    TemplateExpansion expansion = templates().expand("ASK { {{include:t.sparql|?subject=?m}} }");

    int variable = expansion.text().indexOf("?m");
    TemplateOrigin origin = expansion.toSource(variable, variable + 2).origin();

    assertEquals(2, origin.line());
    assertEquals(3, origin.column());
  }

  // ---- fragments ------------------------------------------------------------------------------

  @Test
  public void aFragmentIsWrappedAfterItsPrologueAndMapsBack() {
    String text = "PREFIX cim: <http://iec.ch/TC57/CIM100#>\n\nOPTIONAL { ?s cim:A.a ?a . }";

    TemplateExpansion expansion = templates().expandTemplateFile(text);

    assertTrue(expansion.fragment());
    assertNotNull(QueryFactory.create(expansion.text()));
    int term = expansion.text().indexOf("cim:A.a");
    SourceRange range = expansion.toSource(term, term + 7);
    assertEquals("cim:A.a", text.substring(range.start(), range.end()));
  }

  @Test
  public void aPrologueOnlyTemplateIsAFragment() throws IOException, URISyntaxException {
    String namespaces = Files.readString(example("templates/Namespaces.sparql"));

    TemplateExpansion expansion = templates().expandTemplateFile(namespaces);

    assertTrue(expansion.fragment());
    assertNotNull(QueryFactory.create(expansion.text()));
  }

  @Test
  public void aTemplateEndingInACommentAfterItsPrologueIsAValidFragment() {
    for (String text : new String[] {"# only a comment", "PREFIX ex: <urn:ex#>\n# end"}) {
      TemplateExpansion expansion = templates().expandTemplateFile(text);

      assertTrue(expansion.fragment());
      assertNotNull(QueryFactory.create(expansion.text()));
      int comment = expansion.text().lastIndexOf('#');
      assertEquals(
          new SourceRange(comment, text.length(), null),
          expansion.toSource(comment, text.length()));
      int wrapper = expansion.text().indexOf("SELECT");
      assertEquals(text.length(), expansion.toSource(wrapper, wrapper + 6).start());
    }
  }

  @Test
  public void aQueryWithCommentsInItsPrologueIsNotAFragment() {
    String text =
        "PREFIX # first\n ex: # namespace\n <urn:ex#> # second\nBASE # base\n <urn:b#>\nASK {}";

    assertFalse(templates().expandTemplateFile(text).fragment());
    assertTrue(templates().expandTemplateFile("PREFIX ex: <urn:ex#>\n?s ex:p ?o").fragment());
  }

  @Test
  public void aCompleteQueryIsNotAFragment() {
    String text = "# a query\nPREFIX ex: <http://example.org/>\nselect * where { ?s ex:p ?o }";

    TemplateExpansion expansion = templates().expandTemplateFile(text);

    assertFalse(expansion.fragment());
    assertEquals(text, expansion.text());
  }

  // ---- config -----------------------------------------------------------------------------------

  @Test
  public void rootResolvesAgainstTheConfigFolder() {
    Path configDir = tmp.getRoot().toPath();

    QueryTemplates configured =
        QueryTemplates.fromConfig(
            new TemplatesConfig("sparql/lib", Map.of("g", "urn:g")), configDir);
    QueryTemplates unconfigured = QueryTemplates.fromConfig(null, configDir);

    assertEquals(configDir.resolve("sparql/lib"), configured.root());
    assertEquals(Map.of("g", "urn:g"), configured.graphs());
    assertTrue(configured.configured());
    assertEquals(configDir, unconfigured.root());
    assertFalse(unconfigured.configured());
  }

  // ---- the example layout -----------------------------------------------------------------------

  @Test
  public void theExampleQueryExpandsToAValidConstructQuery() throws Exception {
    Path root = example("");
    QueryTemplates templates =
        new QueryTemplates(root, Map.of("example", "http://example.org/graphs/EQ"), true);
    String text = Files.readString(root.resolve("queries/SynchronousMachine.sparql"));

    TemplateExpansion expansion = templates.expand(text);

    assertEquals(expansion.problems().toString(), 0, expansion.problems().size());
    Query query = QueryFactory.create(expansion.text());
    assertTrue(query.isConstructType());
    String expanded = expansion.text();
    assertTrue(expanded.contains("GRAPH <http://example.org/graphs/EQ>"));
    assertTrue(expanded.contains("?synchronousMachine cim:RotatingMachine.ratedU ?ratedU ."));
    assertFalse(expanded.contains("?subject"));
    assertFalse(expanded.contains("{{"));
  }

  // ---- helpers --------------------------------------------------------------------------------

  private QueryTemplates templates() {
    return new QueryTemplates(tmp.getRoot().toPath(), Map.of(), true);
  }

  private void write(String relative, String content) throws IOException {
    Path file = tmp.getRoot().toPath().resolve(relative);
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
  }

  private static Path example(String relative) throws URISyntaxException {
    Path root = Path.of(QueryTemplatesTest.class.getResource("/templates").toURI());
    return relative.isEmpty() ? root : root.resolve(relative);
  }
}
