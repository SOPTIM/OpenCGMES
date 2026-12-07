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

import de.soptim.opencgmes.cimreader.core.loader.BaseGraphLoadStrategy;
import de.soptim.opencgmes.cimreader.query.dataset.DatasetRepository;
import de.soptim.opencgmes.cimreader.query.dataset.exception.DatasetNotLoadedException;
import de.soptim.opencgmes.cimxml.CimHeaderVocabulary;
import de.soptim.opencgmes.cimxml.graph.DisjointMultiUnion;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.springframework.stereotype.Service;

@Slf4j
@RequiredArgsConstructor
@Service
public class BuildDatasetService implements BuildScenarioDatasetUseCase {

  private final DatasetRepository datasetRepository;

  private record GraphAtTime(Node graph, Instant scenarioTime) {

  }

  @Override
  public DatasetGraph buildScenarioDataset(Collection<String> tsoCollection,
      String requestedTime) throws DatasetNotLoadedException {
    var fullDataset = datasetRepository.requireAndGetDataset();
    var header = fullDataset.getGraph(BaseGraphLoadStrategy.HEADER_GRAPH);
    var scenarioDataset = DatasetGraphFactory.createGeneral();
    var requestedTimeInstant = parseTime(requestedTime);
    findGraphsByProfile(header, tsoCollection).forEach(
        (profile, graphs) -> scenarioDataset.addGraph(profile,
            getUnionProfileGraph(header, graphs, requestedTimeInstant, fullDataset)));
    return scenarioDataset;
  }

  private static Map<Node, Map<String, List<Node>>> findGraphsByProfile(Graph header,
      Collection<String> tsoCollection) {
    Map<Node, Map<String, List<Node>>> graphsByTsoAndProfile = new HashMap<>();
    for (var tso : tsoCollection) {
      var tsoLiteral = NodeFactory.createLiteralString(tso);
      var graphs = header
          .find(Node.ANY, CimHeaderVocabulary.PREDICATE_MODELING_AUTHORITY_SET, tsoLiteral)
          .mapWith(Triple::getSubject)
          .toList();

      for (var graph : graphs) {
        var profiles = header.find(graph, CimHeaderVocabulary.PREDICATE_PROFILE, Node.ANY)
            .mapWith(Triple::getObject)
            .mapWith(p -> p.isLiteral() ? NodeFactory.createURI(p.getLiteralLexicalForm()) : p)
            .toList();
        for (var profile : profiles) {
          graphsByTsoAndProfile.computeIfAbsent(profile, _ -> new HashMap<>())
              .computeIfAbsent(tso, _ -> new ArrayList<>()).add(graph);
        }
      }
    }
    return graphsByTsoAndProfile;
  }

  private static Graph getUnionProfileGraph(Graph header, Map<String, List<Node>> graphsByTso,
      Instant requestedTime, DatasetGraph fullDataset) {
    var disjointMultiUnion = new DisjointMultiUnion();
    for (var tsoGraphs : graphsByTso.values()) {
      findLatestGraphAt(header, tsoGraphs, requestedTime)
          .ifPresent(graph -> disjointMultiUnion.addGraph(fullDataset.getGraph(graph)));
    }
    return disjointMultiUnion;
  }

  private static Optional<Node> findLatestGraphAt(
      Graph header, List<Node> graphs, Instant requestedTime) {
    return graphs.stream()
        .flatMap(graph -> getScenarioTime(header, graph)
            .map(time -> new GraphAtTime(graph, time))
            .stream())
        .filter(candidate -> !candidate.scenarioTime().isAfter(requestedTime))
        // Tie-breaker on the graph name keeps the selection deterministic.
        .max(Comparator.comparing(GraphAtTime::scenarioTime)
            .thenComparing(candidate -> candidate.graph().toString()))
        .map(GraphAtTime::graph);
  }

  private static Optional<Instant> getScenarioTime(Graph header, Node graph) {
    var scenarioTimes = header
        .find(graph, CimHeaderVocabulary.PREDICATE_SCENARIO_TIME, Node.ANY)
        .mapWith(Triple::getObject)
        .toList();
    if (scenarioTimes.isEmpty()) {
      return Optional.empty();
    }
    var value = scenarioTimes.getFirst();
    if (!value.isLiteral()) {
      log.warn("Ignoring graph {}: scenarioTime is not a literal", graph);
      return Optional.empty();
    }
    try {
      return Optional.of(parseTime(value.getLiteralLexicalForm()));
    } catch (DateTimeParseException e) {
      log.warn("Ignoring graph {}: invalid scenarioTime '{}'", graph,
          value.getLiteralLexicalForm());
      return Optional.empty();
    }
  }

  private static Instant parseTime(String value) {
    try {
      return OffsetDateTime.parse(value).toInstant();
    } catch (DateTimeParseException e) {
      return LocalDateTime.parse(value).toInstant(ZoneOffset.UTC);
    }
  }

}