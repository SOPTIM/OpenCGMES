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

package de.soptim.opencgmes.cimxmlcli.validation;

import de.soptim.opencgmes.cimxmlcli.dataset.DatasetAssembler;
import de.soptim.opencgmes.cimxmlcli.dataset.GraphNames;
import de.soptim.opencgmes.cimxmlcli.model.ParsedModel;
import de.soptim.opencgmes.cimxmlcli.schema.LoadedSchema;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.apache.jena.graph.Node;

/**
 * Every FullModel must reference RDFS profiles that are present in the schema folder, and the
 * schema folder must contain the file header profile of the models' CIM version. Without it the
 * header values stay untyped strings and the {@code cgmes:schema:FH} graph is missing.
 */
public final class SchemaAvailableRule implements ValidationRule {

  @Override
  public List<Problem> check(ConversionContext context) {
    final var problems = new ArrayList<Problem>();
    final var knownIris = knownVersionIris(context);
    for (var model : context.models()) {
      if (!model.dataset().isFullModel() || !model.profiles().isEmpty()) {
        continue;
      }
      if (model.headerProfiles().isEmpty()) {
        problems.add(
            Problem.of(model.displayPath(), "the md:FullModel header lists no md:Model.profile"));
        continue;
      }
      // Name only the missing ones; all of them if the combination as a whole does not match
      var missing =
          model.headerProfiles().stream()
              .map(SchemaAvailableRule::iri)
              .filter(iri -> !knownIris.contains(iri))
              .collect(Collectors.toCollection(TreeSet::new));
      if (missing.isEmpty()) {
        missing =
            model.headerProfiles().stream()
                .map(SchemaAvailableRule::iri)
                .collect(Collectors.toCollection(TreeSet::new));
      }
      problems.add(
          new Problem(
              model.displayPath(),
              "no RDFS profile in the schema folder matches md:Model.profile " + missing,
              "Add the RDFS file(s) of this profile to the schema folder."));
    }
    checkHeaderProfiles(context, problems);
    return problems;
  }

  private static void checkHeaderProfiles(ConversionContext context, List<Problem> problems) {
    final var namespaces =
        context.models().stream()
            .filter(m -> m.dataset().isFullModel())
            .map(ParsedModel::cimNamespace)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    // Mixed versions are reported by SingleCimVersionRule
    if (namespaces.size() != 1) {
      return;
    }
    final var namespace = namespaces.iterator().next();
    final var available =
        context.schemas().stream()
            .map(LoadedSchema::profile)
            .anyMatch(p -> p.isHeaderProfile() && namespace.equals(p.getCimNamespace()));
    if (!available) {
      problems.add(
          new Problem(
              GraphNames.SCHEMA_PREFIX + DatasetAssembler.HEADER_KEYWORD,
              "the schema folder has no file header profile for the CIM namespace " + namespace,
              "Add the file header RDFS to the schema folder: FileHeader.rdf for CGMES 2.4.15,"
                  + " Header-AP-Voc-RDFS2020.rdf for CGMES 3.0."));
    }
  }

  private static Set<String> knownVersionIris(ConversionContext context) {
    final var iris = new HashSet<String>();
    for (var schema : context.schemas()) {
      schema.profile().getOwlVersionIris().forEach(n -> iris.add(iri(n)));
    }
    return iris;
  }

  /** Header and RDFS may state an IRI as resource or as literal. */
  private static String iri(Node node) {
    return node.isLiteral() ? node.getLiteralLexicalForm() : node.toString();
  }
}
