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

import de.soptim.opencgmes.cimreader.query.config.Configuration;
import de.soptim.opencgmes.cimreader.query.dataset.exception.DatasetNotLoadedException;
import de.soptim.opencgmes.cimreader.query.service.ServiceUtils;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.apache.jena.query.ARQ;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.QueryParseException;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFLanguages;
import org.apache.jena.riot.resultset.ResultSetLang;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.exec.QueryExec;
import org.apache.jena.sparql.resultset.ResultsWriter;
import org.apache.jena.sparql.syntax.Element;
import org.apache.jena.sparql.syntax.ElementService;
import org.apache.jena.sparql.syntax.ElementSubQuery;
import org.apache.jena.sparql.syntax.ElementVisitorBase;
import org.apache.jena.sparql.syntax.ElementWalker;
import org.apache.jena.sys.JenaSystem;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class QueryService implements QueryResultUseCase {

  private static final Map<String, Lang> RESULT_SET_LANGUAGES = ServiceUtils.languagesByContentType(
      ResultSetLang.RS_JSON, ResultSetLang.RS_XML, ResultSetLang.RS_CSV,
      ResultSetLang.RS_TSV, ResultSetLang.RS_Text);


  private static final Map<String, Lang> GRAPH_LANGUAGES = ServiceUtils.languagesByContentType(
      Lang.TURTLE, Lang.RDFXML, Lang.NTRIPLES, Lang.JSONLD, Lang.RDFJSON, Lang.N3);

  private final Configuration config;

  private final BuildScenarioDatasetUseCase scenarioDatasetBuilder;

  @Override
  public QueryResult getQueryResult(Collection<String> tso, String scenarioTime, String sparql,
      String accept)
      throws DatasetNotLoadedException {
    requireNonBlank(tso, "tso");
    requireNonBlank(scenarioTime, "scenarioTime");
    var query = parseAndValidate(sparql);

    var scenarioDataset = scenarioDatasetBuilder.buildScenarioDataset(tso, scenarioTime);
    return execute(query, scenarioDataset, accept);
  }

  private QueryResult execute(Query query, DatasetGraph dataset, String accept) {
    limitResults(query);
    var available = switch (query.queryType()) {
      case SELECT, ASK -> RESULT_SET_LANGUAGES;
      case CONSTRUCT, DESCRIBE -> GRAPH_LANGUAGES;
      default -> throw new IllegalArgumentException("Unsupported query type: " + query.queryType());
    };
    var lang = ServiceUtils.negotiate(accept, available);
    try (QueryExec exec = QueryExec.dataset(dataset)
        .query(query)
        .set(ARQ.httpServiceAllowed, false)
        .timeout(config.timeout.toMillis(), TimeUnit.MILLISECONDS)
        .build()) {
      var out = new ByteArrayOutputStream();
      var resultsWriter = ResultsWriter.create().lang(lang).build();
      switch (query.queryType()) {
        case SELECT -> resultsWriter.write(out, exec.select());
        case ASK -> resultsWriter.write(out, exec.ask());
        case CONSTRUCT -> RDFDataMgr.write(out, exec.construct(), lang);
        case DESCRIBE -> RDFDataMgr.write(out, exec.describe(), lang);
      }
      return new QueryResult(out.toString(StandardCharsets.UTF_8), lang.getHeaderString());
    }
  }

  private void limitResults(Query query) {
    if (config.maxResults < 0) {
      return;
    }
    if (!query.hasLimit() || query.getLimit() > config.maxResults) {
      query.setLimit(config.maxResults);
    }
  }

  private static Query parseAndValidate(String sparql) {
    requireNonBlank(sparql, "sparql");
    Query query;
    try {
      query = QueryFactory.create(sparql);
    } catch (QueryParseException e) {
      throw new IllegalArgumentException(
          "Invalid or not supported SPARQL query: "
              + e.getMessage(), e);
    }
    rejectServiceClauses(query.getQueryPattern());
    return query;
  }

  private static void rejectServiceClauses(Element element) {
    if (element == null) {
      return;
    }
    ElementWalker.walk(element, new ElementVisitorBase() {
      @Override
      public void visit(ElementService el) {
        throw new IllegalArgumentException("SERVICE clauses are not allowed");
      }

      @Override
      public void visit(ElementSubQuery el) {
        rejectServiceClauses(el.getQuery().getQueryPattern());
      }
    });
  }

  private static void requireNonBlank(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("Parameter '" + name + "' must not be blank");
    }
  }

  private static void requireNonBlank(Collection<String> value, String name) {
    if (value == null || value.isEmpty()) {
      throw new IllegalArgumentException("Parameter '" + name + "' must not be blank");
    }
  }



  private static Map<String, Lang> resultSetLanguages() {
    JenaSystem.init();
    var map = new LinkedHashMap<String, Lang>();
    for (var lang : RDFLanguages.getRegisteredLanguages()) {
      if (ResultSetLang.isRegistered(lang)) {
        map.put(lang.getContentType().getContentTypeStr(), lang);
      }
    }
    return Collections.unmodifiableMap(map);
  }

}