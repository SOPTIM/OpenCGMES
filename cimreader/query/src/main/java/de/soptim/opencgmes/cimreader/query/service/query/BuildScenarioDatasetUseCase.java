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

package de.soptim.opencgmes.cimreader.query.service.query;

import de.soptim.opencgmes.cimreader.query.dataset.exception.DatasetNotLoadedException;
import java.util.Collection;
import org.apache.jena.sparql.core.DatasetGraph;

public interface BuildScenarioDatasetUseCase {

  /**
   * Builds a scenario dataset based on the provided parameters.
   *
   * @param tsoCollection The collection of TSO identifiers to include in the dataset.
   * @param requestedTime The time of the scenario to build.
   * @return The constructed scenario dataset.
   * @throws DatasetNotLoadedException If no dataset is currently loaded.
   */
  DatasetGraph buildScenarioDataset(Collection<String> tsoCollection,
      String requestedTime) throws DatasetNotLoadedException;

}
