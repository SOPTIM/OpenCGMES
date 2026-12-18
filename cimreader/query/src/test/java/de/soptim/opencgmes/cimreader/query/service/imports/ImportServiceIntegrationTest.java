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

package de.soptim.opencgmes.cimreader.query.service.imports;

import static org.junit.jupiter.api.Assertions.*;

import de.soptim.opencgmes.cimreader.core.loader.BaseGraphLoadStrategy;
import de.soptim.opencgmes.cimreader.query.config.Configuration;
import de.soptim.opencgmes.cimreader.query.dataset.DatasetRepository;
import de.soptim.opencgmes.cimreader.query.service.query.BuildDatasetService;
import de.soptim.opencgmes.cimreader.query.service.query.BuildScenarioDatasetUseCase;
import de.soptim.opencgmes.cimreader.query.service.query.QueryResult;
import de.soptim.opencgmes.cimreader.query.service.query.QueryService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.apache.jena.graph.NodeFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

public class ImportServiceIntegrationTest {

  private static final String TSO_A = "http://tso-a.example.org/OperationalPlanning";
  private static final String EQ_FILE = "20260105T0030Z_1D_TSO-A_EQ_001.xml";
  private static final String SSH_FILE = "20260105T0030Z_1D_TSO-A_SSH_001.xml";
  private static final String EQ_MODEL = "urn:uuid:6f44a242-0073-5567-a798-3181bf1718dd";
  private static final String SSH_MODEL = "urn:uuid:214454ca-869c-5e8e-92fe-78752e4342de";

  @TempDir
  Path basePath;

  private DatasetRepository repository;
  private ImportService importService;
  private QueryService queryService;
  private Configuration configuration;
  private BuildScenarioDatasetUseCase buildDatasetService;

  @BeforeEach
  void setUp() {
    repository = new DatasetRepository();
    configuration = new Configuration();
    importService = new ImportService(configuration, repository);
    ReflectionTestUtils.setField(configuration, "basePath", basePath);
    ReflectionTestUtils.setField(configuration, "loadStrategyType",
        ImportService.LoadStrategyType.LAST_GRAPH);
    buildDatasetService = new BuildDatasetService(repository);
    queryService = new QueryService(configuration, buildDatasetService);
    ReflectionTestUtils.setField(queryService, "timeout", Duration.ofSeconds(10));
    ReflectionTestUtils.setField(queryService, "maxResults", 10_000L);
  }

  private void stage(String... resources) throws IOException {
    for (var name : resources) {
      try (var in = getClass().getResourceAsStream("/" + name)) {
        assertNotNull(in, "Missing test resource: " + name);
        Files.copy(in, basePath.resolve(name));
      }
    }
  }

  private static Path singleRunDir(Path parent) throws IOException {
    try (var runs = Files.list(parent)) {
      var all = runs.toList();
      assertEquals(1, all.size(), "Expected exactly one run directory in " + parent);
      return all.getFirst();
    }
  }

  private QueryResult query(String tso, String time, String sparql) {
    return queryService.getQueryResult(List.of(tso), time, sparql, "*/*");
  }

  @Test
  void importsXmlFilesAndPublishesDataset() throws Exception {
    stage(EQ_FILE, SSH_FILE);

    importService.importCimXml();

    assertTrue(repository.isLoaded());
    var dataset = repository.requireAndGetDataset();
    assertTrue(dataset.containsGraph(BaseGraphLoadStrategy.HEADER_GRAPH));
    assertTrue(dataset.containsGraph(NodeFactory.createURI(EQ_MODEL)));
    assertTrue(dataset.containsGraph(NodeFactory.createURI(SSH_MODEL)));
  }

  @Test
  void movesImportedFilesToDoneDirectory() throws Exception {
    stage(EQ_FILE, SSH_FILE);

    importService.importCimXml();

    assertFalse(Files.exists(basePath.resolve(EQ_FILE)));
    assertFalse(Files.exists(basePath.resolve(SSH_FILE)));
    assertFalse(Files.exists(basePath.resolve("failed")));
    try (var processing = Files.list(basePath.resolve("processing"))) {
      assertEquals(0, processing.count());
    }
    var runDir = singleRunDir(basePath.resolve("done"));
    assertTrue(Files.exists(runDir.resolve(EQ_FILE)));
    assertTrue(Files.exists(runDir.resolve(SSH_FILE)));
  }

  @Test
  void failsAndMovesToFailedWhenDependencyIsMissing() throws Exception {
    // SSH depends on EQ, which is not staged
    stage(SSH_FILE);

    assertThrows(Exception.class, importService::importCimXml);

    assertFalse(repository.isLoaded());
    var runDir = singleRunDir(basePath.resolve("failed"));
    assertTrue(Files.exists(runDir.resolve(SSH_FILE)));
    assertFalse(Files.exists(basePath.resolve("done")));
  }

  @Test
  void failedImportKeepsPreviouslyPublishedDataset() throws Exception {
    stage(EQ_FILE, SSH_FILE);
    importService.importCimXml();
    var previous = repository.requireAndGetDataset();

    stage(SSH_FILE);
    assertThrows(Exception.class, importService::importCimXml);

    assertSame(previous, repository.requireAndGetDataset());
  }

  @Test
  void importsZipArchive() throws Exception {
    stage("TSO-B_complete.zip");

    importService.importCimXml();

    assertTrue(repository.isLoaded());
    var runDir = singleRunDir(basePath.resolve("done"));
    assertTrue(Files.exists(runDir.resolve("TSO-B_complete.zip")));
  }

  @Test
  void importedDatasetIsQueryableAtScenarioTime() throws Exception {
    stage(EQ_FILE, SSH_FILE);
    importService.importCimXml();

    var result = query(TSO_A, "2026-01-05T00:30:00Z",
        "SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }");

    for (var profile : List.of("http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0",
        "http://iec.ch/TC57/ns/CIM/SteadyStateHypothesis-EU/3.0")) {
      assertTrue(result.body().contains(profile), "Expected graph " + profile + " in " + result);
    }
  }

  @Test
  void importedDatasetIsEmptyBeforeScenarioTime() throws Exception {
    stage(EQ_FILE, SSH_FILE);
    importService.importCimXml();

    var result = query(TSO_A, "2026-01-05T00:00:00Z",
        "ASK { GRAPH ?g { ?s ?p ?o } }");

    assertTrue(result.body().contains("false"), result.body());
  }

  @Test
  void importedDatasetIsEmptyForUnknownTso() throws Exception {
    stage(EQ_FILE, SSH_FILE);
    importService.importCimXml();

    var result = query("http://unknown.example.org", "2026-01-05T00:30:00Z",
        "ASK { GRAPH ?g { ?s ?p ?o } }");

    assertTrue(result.body().contains("false"), result.body());
  }
}