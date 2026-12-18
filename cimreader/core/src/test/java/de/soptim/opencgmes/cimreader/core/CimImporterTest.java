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

package de.soptim.opencgmes.cimreader.core;

import static de.soptim.opencgmes.cimreader.core.TestModelBuilder.fullModel;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import de.soptim.opencgmes.cimreader.core.exception.ImportException;
import de.soptim.opencgmes.cimreader.core.exception.InvalidImportException;
import de.soptim.opencgmes.cimreader.core.loader.FirstGraphLoadStrategy;
import de.soptim.opencgmes.cimreader.core.loader.LoadStrategy;
import de.soptim.opencgmes.cimreader.core.validation.MissingDependencyIssue;
import de.soptim.opencgmes.cimreader.core.validation.MissingHeaderFieldIssue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class CimImporterTest {

  private static final String NAME = "IdentifiedObject.name";
  private static final Node NAME_PREDICATE =
      NodeFactory.createURI("http://iec.ch/TC57/CIM100#" + NAME);

  private static final String F1 = "urn:uuid:f1";
  private static final String F2 = "urn:uuid:f2";
  private static final String MISSING = "urn:uuid:missing";

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private final CimImporter importer = new CimImporter();

  @Test
  public void importsXmlFiles() throws Exception {
    var f1 = fullModel(F1).element("e1", "ACLineSegment", NAME, "a").writeTo(dir());
    var f2 = fullModel(F2).element("e2", "Breaker", NAME, "b").writeTo(dir());

    var dataset = importer.importCim(List.of(f1, f2), new FirstGraphLoadStrategy());

    assertEquals(Set.of("a"), names(graph(dataset, F1)));
    assertEquals(Set.of("b"), names(graph(dataset, F2)));
  }

  @Test
  public void importsZipAndXmlTogether() throws Exception {
    var zip = zip("models.zip", fullModel(F1).element("e1", "ACLineSegment", NAME, "a"));
    var xml = fullModel(F2).element("e2", "Breaker", NAME, "b").writeTo(dir());

    var dataset = importer.importCim(List.of(zip, xml), new FirstGraphLoadStrategy());

    assertEquals(Set.of("a"), names(graph(dataset, F1)));
    assertEquals(Set.of("b"), names(graph(dataset, F2)));
  }

  @Test
  public void returnsDatasetOfStrategy() throws Exception {
    var expected = DatasetGraphFactory.create();
    var file = fullModel(F1).writeTo(dir());

    var result = importer.importCim(List.of(file), _ -> expected);

    assertSame(expected, result);
  }

  @Test
  public void missingHeaderField_throwsInvalidImportException() throws Exception {
    var file = fullModel(F1).withoutVersion().writeTo(dir());

    var e = assertThrows(InvalidImportException.class,
        () -> importer.importCim(List.of(file), failingStrategy()));

    assertEquals(1, e.getIssues().size());
    assertTrue(e.getIssues().getFirst() instanceof MissingHeaderFieldIssue);
  }

  @Test
  public void missingDependency_throwsInvalidImportException() throws Exception {
    var file = fullModel(F1).dependentOn(MISSING).writeTo(dir());

    var e = assertThrows(InvalidImportException.class,
        () -> importer.importCim(List.of(file), failingStrategy()));

    assertTrue(e.getIssues().stream().anyMatch(i -> i instanceof MissingDependencyIssue));
    assertTrue(e.getMessage().contains(MISSING));
  }

  @Test
  public void unreadableHeader_throwsImportException() throws Exception {
    var file = Files.writeString(dir().resolve("broken.xml"), "this is not xml");

    var e = assertThrows(ImportException.class,
        () -> importer.importCim(List.of(file), failingStrategy()));

    assertEquals(ImportException.class, e.getClass());
    assertNotNull(e.getCause());
  }

  @Test
  public void missingZip_throwsImportException() {
    var missing = tmp.getRoot().toPath().resolve("missing.zip");

    var e = assertThrows(ImportException.class,
        () -> importer.importCim(List.of(missing), failingStrategy()));

    assertTrue(e.getCause() instanceof IOException);
  }

  @Test
  public void strategyFailure_isWrappedInImportException() throws Exception {
    var file = fullModel(F1).writeTo(dir());
    var failure = new IOException("load failed");

    var e = assertThrows(ImportException.class,
        () -> importer.importCim(List.of(file), _ -> {
          throw failure;
        }));

    assertSame(failure, e.getCause());
  }

  @Test
  public void zipIsReleasedAfterImport() throws Exception {
    var zip = zip("models.zip", fullModel(F1));

    importer.importCim(List.of(zip), new FirstGraphLoadStrategy());

    // On Windows deleting a file that is still open fails
    Files.delete(zip);
  }

  @Test
  public void zipIsReleasedAfterValidationFailure() throws Exception {
    var zip = zip("models.zip", fullModel(F1).withoutVersion());

    assertThrows(InvalidImportException.class,
        () -> importer.importCim(List.of(zip), failingStrategy()));

    Files.delete(zip);
  }

  // ---------- helpers ----------

  private Path dir() {
    return tmp.getRoot().toPath();
  }

  private Path zip(String name, TestModelBuilder... models) throws IOException {
    var zip = dir().resolve(name);
    try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
      for (int i = 0; i < models.length; i++) {
        out.putNextEntry(new ZipEntry("model" + i + ".xml"));
        out.write(models[i].toXml().getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
      }
    }
    return zip;
  }

  private static LoadStrategy failingStrategy() {
    return _ -> {
      throw new AssertionError("Strategy must not be called");
    };
  }

  private static Graph graph(DatasetGraph dataset, String iri) {
    var graph = dataset.getGraph(NodeFactory.createURI(iri));
    assertNotNull("Missing graph " + iri, graph);
    return graph;
  }

  private static Set<String> names(Graph graph) {
    Set<String> names = new HashSet<>();
    graph.find(Node.ANY, NAME_PREDICATE, Node.ANY)
        .forEach(t -> names.add(t.getObject().getLiteralLexicalForm()));
    return names;
  }
}