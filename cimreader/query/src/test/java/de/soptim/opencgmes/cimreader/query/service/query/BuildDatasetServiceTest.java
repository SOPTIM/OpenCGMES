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

import static org.junit.jupiter.api.Assertions.*;

import de.soptim.opencgmes.cimreader.core.loader.BaseGraphLoadStrategy;
import de.soptim.opencgmes.cimreader.query.dataset.DatasetRepository;
import de.soptim.opencgmes.cimxml.CimHeaderVocabulary;
import java.util.List;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BuildDatasetServiceTest {

  private static final Node EQ = NodeFactory.createURI("http://example.org/EQ");
  private static final Node SSH = NodeFactory.createURI("http://example.org/SSH");
  private static final Node S = NodeFactory.createURI("urn:test:s");
  private static final Node P = NodeFactory.createURI("urn:test:value");
  private static final Node H = BaseGraphLoadStrategy.HEADER_GRAPH;
  private static final String TIME = "2026-01-05T02:00:00Z";

  private DatasetGraph dataset;
  private BuildDatasetService service;

  @BeforeEach
  void setUp() {
    dataset = DatasetGraphFactory.createGeneral();
    var repo = new DatasetRepository();
    repo.setDataset(dataset);
    service = new BuildDatasetService(repo);
  }

  private Node model(String uri, String tso, Node time, String value, Node... profiles) {
    var g = NodeFactory.createURI(uri);
    dataset.add(H, g, CimHeaderVocabulary.PREDICATE_MODELING_AUTHORITY_SET,
        NodeFactory.createLiteralString(tso));
    for (var p : profiles) {
      dataset.add(H, g, CimHeaderVocabulary.PREDICATE_PROFILE, p);
    }
    if (time != null) {
      dataset.add(H, g, CimHeaderVocabulary.PREDICATE_SCENARIO_TIME, time);
    }
    dataset.add(g, S, P, NodeFactory.createLiteralString(value));
    return g;
  }

  private static Node t(String s) {
    return NodeFactory.createLiteralString(s);
  }

  private static boolean has(DatasetGraph ds, Node profile, String value) {
    return ds.getGraph(profile).contains(S, P, NodeFactory.createLiteralString(value));
  }

  @Test
  void convertsLiteralProfileToUri() {
    model("urn:g:1", "A", t("2026-01-05T00:00:00Z"), "v",
        NodeFactory.createLiteralString(EQ.getURI()));
    var result = service.buildScenarioDataset(List.of("A"), TIME);
    assertTrue(result.containsGraph(EQ));
    assertTrue(has(result, EQ, "v"));
  }

  @Test
  void ignoresGraphWithoutScenarioTime() {
    model("urn:g:1", "A", null, "v", EQ);
    assertFalse(has(service.buildScenarioDataset(List.of("A"), TIME), EQ, "v"));
  }

  @Test
  void ignoresGraphWithNonLiteralScenarioTime() {
    model("urn:g:1", "A", NodeFactory.createURI("urn:not-a-literal"), "v", EQ);
    assertFalse(has(service.buildScenarioDataset(List.of("A"), TIME), EQ, "v"));
  }

  @Test
  void tieBreaksOnGraphNameForEqualScenarioTimes() {
    model("urn:g:a", "A", t("2026-01-05T00:00:00Z"), "first", EQ);
    model("urn:g:b", "A", t("2026-01-05T00:00:00Z"), "second", EQ);
    var result = service.buildScenarioDataset(List.of("A"), TIME);
    assertTrue(has(result, EQ, "second"));
    assertFalse(has(result, EQ, "first"));
  }

  @Test
  void graphWithMultipleProfilesAppearsInEachProfileGraph() {
    model("urn:g:1", "A", t("2026-01-05T00:00:00Z"), "v", EQ, SSH);
    var result = service.buildScenarioDataset(List.of("A"), TIME);
    assertTrue(has(result, EQ, "v"));
    assertTrue(has(result, SSH, "v"));
  }

  @Test
  void unitesGraphsOfDifferentTsosPerProfile() {
    model("urn:g:a", "A", t("2026-01-05T00:00:00Z"), "a", EQ);
    model("urn:g:b", "B", t("2026-01-05T00:00:00Z"), "b", EQ);
    var result = service.buildScenarioDataset(List.of("A", "B"), TIME);
    assertTrue(has(result, EQ, "a"));
    assertTrue(has(result, EQ, "b"));
  }

  @Test
  void unknownTsoYieldsEmptyDataset() {
    model("urn:g:a", "A", t("2026-01-05T00:00:00Z"), "a", EQ);
    assertFalse(service.buildScenarioDataset(List.of("X"), TIME).listGraphNodes().hasNext());
  }
}