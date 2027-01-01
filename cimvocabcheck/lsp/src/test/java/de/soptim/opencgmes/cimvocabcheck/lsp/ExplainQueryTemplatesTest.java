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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import de.soptim.opencgmes.cimvocabcheck.lsp.notebook.NotebookCommandHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Covers the explain command's template expansion when the client names the document. */
public class ExplainQueryTemplatesTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private SchemaManager schemaManager;
  private NotebookCommandHandler notebookCommands;
  private SparqlWorkspaceService service;

  @Before
  public void setUp() {
    schemaManager = new SchemaManager();
    notebookCommands = new NotebookCommandHandler();
    service = new SparqlWorkspaceService(schemaManager, notebookCommands, new NotebookDefaults());
  }

  @After
  public void tearDown() {
    notebookCommands.shutdown();
    schemaManager.shutdown();
  }

  @Test
  public void explainsTheExpandedQueryOfTheNamedDocument() throws Exception {
    Path root = tmp.getRoot().toPath();
    Files.writeString(root.resolve("Where.sparql"), "?subject <http://example.org/p> ?o .");
    String uri = root.resolve("q.sparql").toUri().toString();

    String plan =
        explain(
            "SELECT * WHERE { {{include:Where.sparql|?subject=?s}} {{include:Gone.sparql}} }", uri);

    assertTrue(plan, plan.contains("(triple ?s <http://example.org/p> ?o)"));
    assertFalse(plan, plan.contains("?subject"));
    assertTrue(plan, plan.startsWith("# Template problems\n- Template not found: 'Gone.sparql'"));
    assertTrue(plan, plan.contains("# Algebra"));
  }

  @Test
  public void withoutADocumentTheTextIsExplainedAsIs() throws Exception {
    String plan = explain("ASK { ?s ?p ?o }", null);

    assertFalse(plan, plan.contains("Template problems"));
    assertTrue(plan, plan.contains("# Algebra"));
  }

  private String explain(String text, String uri) throws Exception {
    List<Object> args = uri == null ? List.of(text) : List.of(text, uri);
    return (String)
        service
            .executeCommand(
                new ExecuteCommandParams(SparqlWorkspaceService.CMD_EXPLAIN_QUERY, args))
            .get();
  }
}
