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

package de.soptim.opencgmes.cimvocabcheck.core.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code "templates"} block of the {@code "cimvocabcheck"} section: settings for SPARQL query
 * templates, expanded by {@link de.soptim.opencgmes.cimvocabcheck.core.template.QueryTemplates}.
 *
 * <pre>{@code
 * "templates": {
 *   "root": ".",
 *   "graphs": { "example": "http://example.org/graphs/EQ" }
 * }
 * }</pre>
 *
 * @param root the folder {@code {{include:<path>}}} paths are resolved against, relative to the
 *     config file; {@code null} means the config file's own folder.
 * @param graphs maps the name of each {@code {{graph:<name>}}} placeholder to the graph it stands
 *     for: an absolute IRI (written as {@code <iri>}), or a SPARQL variable such as {@code ?g};
 *     never {@code null} after construction.
 */
public record TemplatesConfig(
    @JsonProperty("root") String root, @JsonProperty("graphs") Map<String, String> graphs) {

  /** Defaults {@code graphs} to an empty map and drops entries without a value. */
  public TemplatesConfig {
    Map<String, String> copy = new LinkedHashMap<>();
    if (graphs != null) {
      graphs.forEach(
          (name, graph) -> {
            if (name != null && graph != null) {
              copy.put(name, graph);
            }
          });
    }
    graphs = Collections.unmodifiableMap(copy);
  }
}
