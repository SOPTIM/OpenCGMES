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

package de.soptim.opencgmes.cimvocabcheck.lsp.notebook;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.gson.annotations.SerializedName;

/**
 * One named connection from the {@code "cimnotebook"} section of {@code opencgmes.jsonc}, read by
 * {@link NotebookConfigLoader} (Jackson) and answered to the client by the {@code
 * cimvocabcheck.notebook.listConnections} command (lsp4j's Gson) — hence the double annotations on
 * {@code isDefault}, whose JSON name {@code default} is a Java keyword.
 *
 * <p>Deliberately carries <b>no credentials</b>: the config file only declares the {@code
 * authType}, and the client keeps secrets in VS Code SecretStorage — passwords never live in {@code
 * opencgmes.jsonc} and never leave the client except inside an execute request.
 *
 * @param name the connection's name, referenced by {@code # [endpoint=<name>]} directives.
 * @param url the SPARQL query endpoint URL.
 * @param updateUrl optional SPARQL Update endpoint; {@code null} lets the client derive it.
 * @param shaclUrl optional SHACL service endpoint; {@code null} lets the client derive it.
 * @param authType {@code "basic"} when the endpoint needs credentials, else {@code null}/"none".
 * @param isDefault whether cells without a directive use this connection ({@code "default"} in
 *     JSON).
 * @param schema where cells running against this connection take their validation schema from:
 *     {@code "endpoint"} (or {@code null}, the default) loads it from {@code url}; {@code
 *     "workspace"} uses the workspace schema of {@code opencgmes.jsonc} instead — for endpoints
 *     that serve instance data only and host no RDFS profiles.
 */
public record NotebookConnection(
    String name,
    String url,
    String updateUrl,
    String shaclUrl,
    String authType,
    @JsonProperty("default") @SerializedName("default") boolean isDefault,
    String schema) {

  /** The {@code schema} value that selects the workspace schema. */
  public static final String SCHEMA_WORKSPACE = "workspace";

  /** Whether cells running against this connection validate against the workspace schema. */
  public boolean usesWorkspaceSchema() {
    return SCHEMA_WORKSPACE.equals(schema);
  }
}
