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

package de.soptim.opencgmes.cimreader.core;

import static de.soptim.opencgmes.cimreader.core.TestModelBuilder.fullModel;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import de.soptim.opencgmes.cimreader.core.source.ModelSource;
import java.util.Comparator;
import java.util.List;
import org.junit.Test;

public class CimSorterTest {

  private static final String EQ2 = "http://iec.ch/TC57/ns/CIM/SteadyStateHypothesis-EU/3.0";

  @Test
  public void emptyInput_returnsNoGroups() {
    assertTrue(CimSorter.groupAndSort(List.of()).isEmpty());
  }

  @Test
  public void sameKey_isGroupedAndSortedByScenarioTime() {
    var a = source(fullModel("urn:a").scenarioTime("2026-01-03T00:00:00Z"));
    var b = source(fullModel("urn:b").scenarioTime("2026-01-01T00:00:00Z"));
    var c = source(fullModel("urn:c").scenarioTime("2026-01-02T00:00:00Z"));

    var result = CimSorter.groupAndSort(List.of(a, b, c));

    assertEquals(List.of(List.of(b, c, a)), result);
  }

  @Test
  public void differentModelingAuthoritySet_createsSeparateGroups() {
    var a = source(fullModel("urn:a").modelingAuthoritySet("http://example.com/a"));
    var b = source(fullModel("urn:b").modelingAuthoritySet("http://example.com/b"));

    assertGroups(CimSorter.groupAndSort(List.of(a, b)), List.of(a), List.of(b));
  }

  @Test
  public void differentVersion_createsSeparateGroups() {
    var a = source(fullModel("urn:a").version("1"));
    var b = source(fullModel("urn:b").version("2"));

    assertGroups(CimSorter.groupAndSort(List.of(a, b)), List.of(a), List.of(b));
  }

  @Test
  public void differentProfiles_createSeparateGroups() {
    var a = source(fullModel("urn:a"));
    var b = source(fullModel("urn:b").withoutProfiles().profile(EQ2));

    assertGroups(CimSorter.groupAndSort(List.of(a, b)), List.of(a), List.of(b));
  }

  @Test
  public void surroundingWhitespace_isIgnoredForKeyAndScenarioTime() {
    var a = source(fullModel("urn:a").version(" 1 ")
        .modelingAuthoritySet(" http://example.com/mas ")
        .scenarioTime(" 2026-01-02T00:00:00Z "));
    var b = source(fullModel("urn:b"));

    assertEquals(List.of(List.of(b, a)), CimSorter.groupAndSort(List.of(a, b)));
  }

  @Test
  public void missingScenarioTime_isSortedFirst() {
    var a = source(fullModel("urn:a"));
    var b = source(fullModel("urn:b").withoutScenarioTime());

    assertEquals(List.of(List.of(b, a)), CimSorter.groupAndSort(List.of(a, b)));
  }

  @Test
  public void missingKeyFields_areGroupedTogether() {
    var a = source(fullModel("urn:a").withoutVersion().withoutModelingAuthoritySet()
        .withoutProfiles().scenarioTime("2026-01-02T00:00:00Z"));
    var b = source(fullModel("urn:b").withoutVersion().withoutModelingAuthoritySet()
        .withoutProfiles());
    var c = source(fullModel("urn:c"));

    assertGroups(CimSorter.groupAndSort(List.of(a, b, c)), List.of(b, a), List.of(c));
  }

  @Test(expected = NumberFormatException.class)
  public void nonNumericVersion_throws() {
    CimSorter.groupAndSort(List.of(source(fullModel("urn:a").version("x"))));
  }

  private static ModelSource source(TestModelBuilder builder) {
    return new ModelSource(builder.toHeader(), null);
  }

  @SafeVarargs
  private static void assertGroups(List<List<ModelSource>> actual,
      List<ModelSource>... expected) {
    Comparator<List<ModelSource>> byFirstModel =
        Comparator.comparing(g -> g.getFirst().header().getModel().getURI());
    var sortedActual = actual.stream().sorted(byFirstModel).toList();
    var sortedExpected = List.of(expected).stream().sorted(byFirstModel).toList();
    assertEquals(sortedExpected, sortedActual);
  }
}