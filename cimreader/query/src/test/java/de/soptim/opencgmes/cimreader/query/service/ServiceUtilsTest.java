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

package de.soptim.opencgmes.cimreader.query.service;

import static org.junit.jupiter.api.Assertions.*;

import de.soptim.opencgmes.cimreader.query.dataset.exception.NotAcceptableException;
import java.util.List;
import java.util.Map;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.resultset.ResultSetLang;
import org.junit.jupiter.api.Test;

class ServiceUtilsTest {

  private static final Map<String, Lang> AVAILABLE = ServiceUtils.languagesByContentType(
      ResultSetLang.RS_JSON, ResultSetLang.RS_XML, ResultSetLang.RS_CSV);

  @Test
  void mapsContentTypesInInsertionOrder() {
    assertEquals(List.of("application/sparql-results+json",
        "application/sparql-results+xml", "text/csv"), List.copyOf(AVAILABLE.keySet()));
  }

  @Test
  void returnedMapIsUnmodifiable() {
    assertThrows(UnsupportedOperationException.class,
        () -> AVAILABLE.put("text/turtle", Lang.TURTLE));
  }

  @Test
  void blankOrNullAcceptFallsBackToFirstLanguage() {
    assertEquals(ResultSetLang.RS_JSON, ServiceUtils.negotiate(null, AVAILABLE));
    assertEquals(ResultSetLang.RS_JSON, ServiceUtils.negotiate("  ", AVAILABLE));
  }

  @Test
  void respectsQualityValues() {
    assertEquals(ResultSetLang.RS_XML, ServiceUtils.negotiate(
        "application/sparql-results+json;q=0.5, application/sparql-results+xml", AVAILABLE));
  }

  @Test
  void matchesPartialWildcard() {
    assertEquals(ResultSetLang.RS_CSV, ServiceUtils.negotiate("text/*", AVAILABLE));
  }

  @Test
  void throwsWhenNothingMatches() {
    var ex = assertThrows(NotAcceptableException.class,
        () -> ServiceUtils.negotiate("image/png", AVAILABLE));
    assertTrue(ex.getMessage().contains("text/csv"));
  }
}