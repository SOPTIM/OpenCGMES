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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.soptim.opencgmes.cimreader.core.loader.BaseGraphLoadStrategy;
import de.soptim.opencgmes.cimreader.query.config.Configuration;
import de.soptim.opencgmes.cimreader.query.dataset.DatasetRepository;
import de.soptim.opencgmes.cimreader.query.dataset.exception.DatasetNotLoadedException;
import de.soptim.opencgmes.cimreader.query.dataset.exception.NotAcceptableException;
import de.soptim.opencgmes.cimxml.CimHeaderVocabulary;
import java.time.Duration;
import java.util.List;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

public class QueryServiceTest {

  private static final String EQ = "http://entsoe.eu/CIM/EquipmentCore/3/1";
  private static final Node P_VALUE = NodeFactory.createURI("urn:test:value");
  private static final Node SUBJECT = NodeFactory.createURI("urn:test:s");

  private DatasetRepository repository;
  private QueryService service;
  private DatasetGraph dataset;
  private Configuration configuration;
  private BuildScenarioDatasetUseCase buildDatasetService;

  @BeforeEach
  void setUp() {
    repository = new DatasetRepository();
    configuration = new Configuration();
    buildDatasetService = new BuildDatasetService(repository);
    ReflectionTestUtils.setField(configuration, "timeout", Duration.ofSeconds(5));
    ReflectionTestUtils.setField(configuration, "maxResults", 10_000L);
    service = new QueryService( configuration, buildDatasetService);


    dataset = DatasetGraphFactory.createGeneral();
    addModel("urn:g:a1", "TSO-A", EQ, "2026-01-05T00:30:00Z", "a1");
    addModel("urn:g:a2", "TSO-A", EQ, "2026-01-05T01:30:00Z", "a2");
    addModel("urn:g:b1", "TSO-B", EQ, "2026-01-05T00:30:00Z", "b1");
    repository.setDataset(dataset);
  }

  private void addModel(String graphUri, String tso, String profile, String time, String value) {
    var graph = NodeFactory.createURI(graphUri);
    var header = BaseGraphLoadStrategy.HEADER_GRAPH;
    dataset.add(header, graph, CimHeaderVocabulary.PREDICATE_MODELING_AUTHORITY_SET,
        NodeFactory.createLiteralString(tso));
    dataset.add(header, graph, CimHeaderVocabulary.PREDICATE_PROFILE,
        NodeFactory.createURI(profile));
    dataset.add(header, graph, CimHeaderVocabulary.PREDICATE_SCENARIO_TIME,
        NodeFactory.createLiteralString(time));
    dataset.add(graph, SUBJECT, P_VALUE, NodeFactory.createLiteralString(value));
  }

  private QueryResult query(String tso, String time, String sparql) {
    return service.getQueryResult(List.of(tso), time, sparql, "*/*");
  }

  private QueryResult selectValues(String tso, String time) {
    return query(tso, time, "SELECT ?v WHERE { GRAPH ?g { ?s <urn:test:value> ?v } }");
  }

  @Test
  void unitesLatestGraphsOfMultipleTsos() {
    var body = service.getQueryResult(List.of("TSO-A", "TSO-B"), "2026-01-05T02:00:00Z",
        "SELECT ?v WHERE { GRAPH ?g { ?s <urn:test:value> ?v } }", "*/*").body();
    assertTrue(body.contains("\"a2\"") && body.contains("\"b1\""));
    assertFalse(body.contains("\"a1\""));
  }

  @Test
  void exposesGraphsNamedByProfile() {
    var body = query("TSO-A", "2026-01-05T02:00:00Z",
        "SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }").body();
    assertTrue(body.contains(EQ));
    assertFalse(body.contains("urn:g:a2"));
  }

  @Test
  void defaultsToJsonForSelect() {
    assertEquals("application/sparql-results+json",
        selectValues("TSO-A", "2026-01-05T02:00:00Z").mediaType());
  }

  @Test
  void negotiatesXmlResultFormat() {
    var result = service.getQueryResult(List.of("TSO-A"), "2026-01-05T02:00:00Z",
        "ASK {}", "application/sparql-results+xml");
    assertEquals("application/sparql-results+xml", result.mediaType());
    assertTrue(result.body().contains("<boolean>true</boolean>"));
  }

  @Test
  void negotiatesNTriplesForConstruct() {
    var result = service.getQueryResult(List.of("TSO-A"), "2026-01-05T02:00:00Z",
        "CONSTRUCT { ?s ?p ?o } WHERE { GRAPH ?g { ?s ?p ?o } }", "application/n-triples");
    assertEquals("application/n-triples", result.mediaType());
    assertTrue(result.body().contains("<urn:test:s> <urn:test:value> \"a2\""));
  }

  @Test
  void treatsBlankAcceptAsWildcard() {
    var result = service.getQueryResult(List.of("TSO-A"), "2026-01-05T02:00:00Z", "ASK {}", null);
    assertEquals("application/sparql-results+json", result.mediaType());
  }

  @Test
  void rejectsUnsupportedAccept() {
    assertThrows(NotAcceptableException.class, () -> service.getQueryResult(
        List.of("TSO-A"), "2026-01-05T02:00:00Z", "ASK {}", "image/png"));
    assertThrows(NotAcceptableException.class, () -> service.getQueryResult(
        List.of("TSO-A"), "2026-01-05T02:00:00Z",
        "CONSTRUCT WHERE { ?s ?p ?o }", "application/sparql-results+json"));
  }

  @Test
  void selectsLatestGraphAtOrBeforeRequestedTime() {
    var result = selectValues("TSO-A", "2026-01-05T01:00:00Z");
    assertTrue(result.body().contains("\"a1\""));
    assertFalse(result.body().contains("\"a2\""));
  }

  @Test
  void selectsNewerGraphWhenRequestedTimeIsLater() {
    var result = selectValues("TSO-A", "2026-01-05T02:00:00Z");
    assertTrue(result.body().contains("\"a2\""));
    assertFalse(result.body().contains("\"a1\""));
  }

  @Test
  void includesGraphWithExactScenarioTime() {
    assertTrue(selectValues("TSO-A", "2026-01-05T01:30:00Z").body().contains("\"a2\""));
  }

  @Test
  void returnsNoBindingsWhenRequestedTimeIsBeforeAllGraphs() {
    var result = selectValues("TSO-A", "2026-01-04T00:00:00Z");
    assertFalse(result.body().contains("\"a1\"") || result.body().contains("\"a2\""));
  }

  @Test
  void filtersByTso() {
    var result = selectValues("TSO-B", "2026-01-05T02:00:00Z");
    assertTrue(result.body().contains("\"b1\""));
    assertFalse(result.body().contains("\"a2\""));
  }

  @Test
  void acceptsLocalDateTimeAsUtc() {
    assertTrue(selectValues("TSO-A", "2026-01-05T01:00:00").body().contains("\"a1\""));
  }

  @Test
  void acceptsOffsetDateTime() {
    // 02:00+01:00 == 01:00Z
    assertTrue(selectValues("TSO-A", "2026-01-05T02:00:00+01:00").body().contains("\"a1\""));
  }

  @Test
  void ignoresGraphsWithInvalidScenarioTime() {
    addModel("urn:g:bad", "TSO-C", EQ, "not-a-date", "bad");
    assertFalse(selectValues("TSO-C", "2026-01-05T02:00:00Z").body().contains("\"bad\""));
  }

  @Test
  void askQueryReturnsJsonBoolean() {
    var result = query("TSO-A", "2026-01-05T02:00:00Z",
        "ASK { GRAPH ?g { ?s <urn:test:value> \"a2\" } }");
    assertTrue(result.body().contains("\"boolean\"") && result.body().contains("true"));
  }

  @Test
  void constructQueryReturnsTurtle() {
    var result = query("TSO-A", "2026-01-05T02:00:00Z",
        "CONSTRUCT { ?s ?p ?o } WHERE { GRAPH ?g { ?s ?p ?o } }");
    assertTrue(result.body().contains("urn:test:value"));
    assertTrue(result.body().contains("\"a2\""));
  }

  @Test
  void limitsResultsToMaxResults() {
    ReflectionTestUtils.setField(service, "maxResults", 1L);
    var g = NodeFactory.createURI("urn:g:a2");
    dataset.add(g, NodeFactory.createURI("urn:test:s2"), P_VALUE,
        NodeFactory.createLiteralString("a2-second"));

    var result = selectValues("TSO-A", "2026-01-05T02:00:00Z");
    assertEquals(1, result.body().split("\"type\"").length - 1);
  }

  @Test
  void rejectsServiceClause() {
    var ex = assertThrows(IllegalArgumentException.class, () -> query(
        "TSO-A", "2026-01-05T02:00:00Z",
        "SELECT * WHERE { SERVICE <http://example.org/sparql> { ?s ?p ?o } }"));
    assertTrue(ex.getMessage().contains("SERVICE"));
  }

  @Test
  void rejectsServiceClauseInSubQuery() {
    assertThrows(IllegalArgumentException.class, () -> query(
        "TSO-A", "2026-01-05T02:00:00Z",
        "SELECT * WHERE { { SELECT * WHERE { SERVICE <http://x> { ?s ?p ?o } } } }"));
  }

  @Test
  void rejectsInvalidSparql() {
    assertThrows(IllegalArgumentException.class,
        () -> query("TSO-A", "2026-01-05T02:00:00Z", "SELECT WHERE {"));
  }

  @Test
  void rejectsUpdateQueries() {
    assertThrows(IllegalArgumentException.class, () -> query(
        "TSO-A", "2026-01-05T02:00:00Z", "DELETE WHERE { ?s ?p ?o }"));
  }

  @Test
  void rejectsBlankParameters() {
    assertThrows(IllegalArgumentException.class,
        () -> query(" ", "2026-01-05T02:00:00Z", "ASK {}"));
    assertThrows(IllegalArgumentException.class,
        () -> query("TSO-A", "", "ASK {}"));
    assertThrows(IllegalArgumentException.class,
        () -> query("TSO-A", "2026-01-05T02:00:00Z", null));
  }

  @Test
  void rejectsInvalidScenarioTime() {
    assertThrows(java.time.format.DateTimeParseException.class,
        () -> query("TSO-A", "yesterday", "ASK {}"));
  }

  @Test
  void failsWhenNoDatasetLoaded() {
    repository.clear();
    assertThrows(DatasetNotLoadedException.class,
        () -> query("TSO-A", "2026-01-05T02:00:00Z", "ASK {}"));
  }

  @Test
  void negativeMaxResultsDisablesLimit() {
    ReflectionTestUtils.setField(configuration, "maxResults", -1L);
    dataset.add(NodeFactory.createURI("urn:g:a2"), NodeFactory.createURI("urn:test:s2"),
        P_VALUE, NodeFactory.createLiteralString("a2-second"));
    var body = selectValues("TSO-A", "2026-01-05T02:00:00Z").body();
    assertTrue(body.contains("a2-second") && body.contains("\"a2\""));
  }

  @Test
  void keepsSmallerUserLimit() {
    dataset.add(NodeFactory.createURI("urn:g:a2"), NodeFactory.createURI("urn:test:s2"),
        P_VALUE, NodeFactory.createLiteralString("a2-second"));
    var body = query("TSO-A", "2026-01-05T02:00:00Z",
        "SELECT ?v WHERE { GRAPH ?g { ?s <urn:test:value> ?v } } LIMIT 1").body();
    assertEquals(1, body.split("\"type\"").length - 1);
  }

  @Test
  void describeQueryWithoutPatternIsSupported() {
    var result = service.getQueryResult(List.of("TSO-A"), "2026-01-05T02:00:00Z",
        "DESCRIBE <urn:test:s>", "application/n-triples");
    assertEquals("application/n-triples", result.mediaType());
  }

  @Test
  void negotiatesCsvForSelect() {
    var result = service.getQueryResult(List.of("TSO-A"), "2026-01-05T02:00:00Z",
        "SELECT ?v WHERE { GRAPH ?g { ?s <urn:test:value> ?v } }", "text/csv");
    assertTrue(result.mediaType().startsWith("text/csv"));
    assertTrue(result.body().startsWith("v"));
  }

  @Test
  void rejectsEmptyOrNullTsoCollection() {
    assertThrows(IllegalArgumentException.class, () -> service.getQueryResult(
        List.of(), "2026-01-05T02:00:00Z", "ASK {}", "*/*"));
    assertThrows(IllegalArgumentException.class, () -> service.getQueryResult(
        null, "2026-01-05T02:00:00Z", "ASK {}", "*/*"));
  }
}