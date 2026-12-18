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

package de.soptim.opencgmes.cimreader.query.dataset;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.soptim.opencgmes.cimreader.query.dataset.exception.DatasetNotLoadedException;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.Test;

public class DatasetRepositoryTest {

  private final DatasetRepository repository = new DatasetRepository();

  @Test
  void isEmptyInitially() {
    assertFalse(repository.isLoaded());
    assertTrue(repository.current().isEmpty());
    assertThrows(DatasetNotLoadedException.class, repository::requireAndGetDataset);
  }

  @Test
  void publishMakesDatasetAvailable() {
    var dataset = DatasetGraphFactory.createGeneral();
    repository.setDataset(dataset);

    assertTrue(repository.isLoaded());
    assertSame(dataset, repository.requireAndGetDataset());
    assertSame(dataset, repository.current().orElseThrow());
  }

  @Test
  void clearRemovesDataset() {
    repository.setDataset(DatasetGraphFactory.createGeneral());
    repository.clear();

    assertFalse(repository.isLoaded());
    assertThrows(DatasetNotLoadedException.class, repository::requireAndGetDataset);
  }
}