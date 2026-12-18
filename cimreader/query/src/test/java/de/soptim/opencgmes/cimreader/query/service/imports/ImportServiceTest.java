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

import de.soptim.opencgmes.cimreader.query.config.Configuration;
import de.soptim.opencgmes.cimreader.query.dataset.DatasetRepository;
import de.soptim.opencgmes.cimreader.query.dataset.exception.ConfigurationException;
import de.soptim.opencgmes.cimreader.query.dataset.exception.ImportInProgressException;
import de.soptim.opencgmes.cimreader.query.dataset.exception.NoContentException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

public class ImportServiceTest {

  @TempDir
  Path basePath;

  private DatasetRepository repository;
  private ImportService service;
  private Configuration configuration;

  @BeforeEach
  void setUp() {
    repository = new DatasetRepository();
    configuration = new Configuration();
    ReflectionTestUtils.setField(configuration, "basePath", basePath);
    ReflectionTestUtils.setField(configuration, "loadStrategyType",
        ImportService.LoadStrategyType.LAST_GRAPH);
    service = new ImportService(configuration, repository);
  }

  @Test
  void failsWhenBasePathIsNotADirectory() throws Exception {
    var file = Files.createFile(basePath.resolve("file.txt"));
    ReflectionTestUtils.setField(configuration, "basePath", file);
    assertThrows(ConfigurationException.class, service::importCimXml);
  }

  @Test
  void failsWhenDirectoryIsEmpty() {
    assertThrows(NoContentException.class, service::importCimXml);
    assertFalse(repository.isLoaded());
  }

  @Test
  void ignoresSubdirectoriesWhenListingFiles() throws Exception {
    Files.createDirectories(basePath.resolve("done"));
    assertThrows(NoContentException.class, service::importCimXml);
  }

  @Test
  void movesFilesToFailedOnInvalidInput() throws Exception {
    Files.writeString(basePath.resolve("broken.xml"), "this is not CIM XML");

    assertThrows(Exception.class, service::importCimXml);

    assertFalse(repository.isLoaded());
    assertFalse(Files.exists(basePath.resolve("broken.xml")));
    try (var runs = Files.list(basePath.resolve("failed"))) {
      var runDir = runs.findFirst().orElseThrow();
      assertTrue(Files.exists(runDir.resolve("broken.xml")));
    }
    try (var processing = Files.list(basePath.resolve("processing"))) {
      assertEquals(0, processing.count());
    }
  }

  @Test
  void rejectsConcurrentImport() throws Exception {
    var lock = (ReentrantLock) ReflectionTestUtils.getField(service, "importLock");
    var holder = new Thread(lock::lock);
    holder.start();
    holder.join();

    assertThrows(ImportInProgressException.class, service::importCimXml);
  }

  @Test
  void loadStrategyTypesCreateStrategies() {
    for (var type : ImportService.LoadStrategyType.values()) {
      assertNotNull(type.create());
    }
  }
}