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

package de.soptim.opencgmes.cimvocabcheck.core;

/**
 * The scaffold written by {@code cimvocabcheck init} (and the editor "Create config" actions): a
 * commented {@code opencgmes.jsonc} that documents every CIMVocabCheck setting. Most settings are
 * pre-commented; configure {@code schemas}/{@code schemasDirectory} to point CIMVocabCheck at the
 * CGMES (or other RDFS/OWL) profiles to validate against.
 *
 * <p>The template relies on JSON-with-comments, which the config loaders accept.
 */
public final class ConfigTemplate {

  private ConfigTemplate() {}

  /** The file name CIMVocabCheck discovers, walking up from a document to the filesystem root. */
  public static final String FILE_NAME = "opencgmes.jsonc";

  private static final String TEMPLATE =
      """
      {
        // Configuration for OpenCGMES tools. CIMVocabCheck reads the "cimvocabcheck" section.
        "cimvocabcheck": {
          // Point CIMVocabCheck at the RDFS/OWL profiles to validate against. Without a schema
          // here (and without a "# [endpoint=...]" directive in the query), CIMVocabCheck performs
          // a syntax-only check. A SPARQL endpoint that hosts the schema needs no config.

          // --- Schemas -----------------------------------------------------------------
          // Your CGMES (or other RDFS/OWL) profiles. Paths are relative to this file.
          // Pick ONE of the following:
          // "schemasDirectory": "schemas",
          // "schemas": ["schemas/MyEquipment.rdf", "schemas/MyTopology.rdf"],

          // --- Strictness --------------------------------------------------------------
          // "permissive" | "default" | "strict" | "pedantic"
          "strictness": "default"

          // --- Named graphs ------------------------------------------------------------
          // Restrict each instance named graph to the profile(s) that constrain it.
          // "namedGraphs": {
          //   "urn:uuid:eq-network": ["http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0"]
          // },

          // --- Prefixes ----------------------------------------------------------------
          // Override the built-in SPARQL prefix map. Omit to keep the defaults.
          // "prefixes": { "cim": "http://iec.ch/TC57/CIM100#" },

          // --- Standard vocabulary check ----------------------------------------------
          // "check" (default) flags typos in rdf/rdfs/owl/sh terms; "ignore" disables it.
          // "standardVocabulary": "check"

          // --- Per-check severity -------------------------------------------------------
          // Override the severity of individual checks by code: "off" | "info" | "warn" |
          // "error". A code listed here keeps that severity whatever the strictness level is.
          // "rules": { "PROPERTY_MAY_BE_ABSENT": "off" },

          // --- Custom CIM namespaces ----------------------------------------------------
          // Map non-standard "cim" namespace URIs to the built-in profile shape that matches
          // their ontology conventions: "cim16" (CGMES 2.4.15), "cim17"/"cim18" (CGMES 3.0+).
          // "cimNamespaces": { "http://example.org/CIM-Custom#": "cim17" },

          // --- Query templates ----------------------------------------------------------
          // Queries can pull in shared fragments with {{include:<path>}} (rename a variable
          // of the template with {{include:<path>|?subject=?machine}}) and name graphs with
          // {{graph:<name>}}. Include paths resolve against "root", relative to this file
          // (default: this file's folder); "graphs" maps each placeholder to its graph IRI.
          // "templates": {
          //   "root": ".",
          //   "graphs": { "example": "http://example.org/graphs/EQ" }
          // }
        }

        // CIM Notebooks (VS Code) read the "cimnotebook" section: named connections that
        // cells reference with "# [endpoint=<name>]", plus execution defaults. Passwords
        // NEVER belong in this file — declare "authType": "basic" and CIMNotebook keeps
        // the credentials in VS Code secret storage.
        // "cimnotebook": {
        //   "connections": [
        //     { "name": "local-fuseki", "url": "http://localhost:3030/cgmes/query", "default": true },
        //     { "name": "prod", "url": "https://sparql.example.org/query", "authType": "basic" }
        //   ],
        //   "queryTimeoutSeconds": 30,
        //   "maxRows": 10000
        // }
      }
      """;

  /** Returns the commented {@code opencgmes.jsonc} scaffold. */
  public static String defaultJson() {
    return TEMPLATE;
  }
}
