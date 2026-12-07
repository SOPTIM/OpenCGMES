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

package de.soptim.opencgmes.cimreader.core.loader;

import de.soptim.opencgmes.cimreader.core.source.ModelSource;
import java.io.IOException;
import java.util.List;
import org.apache.jena.graph.Graph;
import org.apache.jena.query.Dataset;
import org.apache.jena.sparql.core.DatasetGraph;

/**
 * Defines a strategy for loading model sources into a Jena DatasetGraph.
 */
public interface LoadStrategy {

  /**
   * Loads the given model sources into a Jena DatasetGraph.
   *
   * @param modelSources A list of lists of ModelSource objects to be loaded.
   * @return A DatasetGraph containing the loaded data.
   * @throws IOException If an I/O error occurs during loading.
   */
  DatasetGraph load(List<List<ModelSource>> modelSources) throws IOException;

}
