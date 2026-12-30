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

package de.soptim.opencgmes.cimxml.sparql.core;

import static de.soptim.opencgmes.cimxml.CimHeaderVocabulary.NS_MD;
import static de.soptim.opencgmes.cimxml.CimHeaderVocabulary.PREDICATE_SUPERSEDES;
import static de.soptim.opencgmes.cimxml.CimHeaderVocabulary.TYPE_FULL_MODEL;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import de.soptim.opencgmes.cimxml.parser.CimXmlParser;
import de.soptim.opencgmes.cimxml.writer.CimXmlWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.ErrorHandlerFactory;
import org.apache.jena.vocabulary.RDF;
import org.junit.Test;

public class TestCimDifferenceModels {
  private static final String BASE = "urn:uuid:c591a892-9900-4bdb-b56f-fdaaeb252f76";
  private static final String TARGET = "urn:uuid:bb554348-574c-4c28-8733-51f51eb6db65";
  private static final String OBJECT = "_a216db34-8053-40c0-96ea-5236740cc9ea";
  private static final String OTHER = "_bac2ad6c-d1a4-4f15-9c4a-0d06b95631ea";
  private static final String CIM = "http://iec.ch/TC57/CIM100#";
  private static final String PROFILE = "<md:Model.profile>http://example.org/EQ</md:Model.profile>";
  private static final Node CREATED = NodeFactory.createURI(NS_MD + "Model.created");
  private static final Path PROFILES = Path.of("testing/application-profiles-library");
  private final CimXmlParser parser = new CimXmlParser(ErrorHandlerFactory.errorHandlerNoWarnings);
  private final CimDifferenceModels models = new CimDifferenceModels(parser.getCimProfileRegistry());

  private CimDatasetGraph full(String id, String profiles, String body) {
    return parse("""
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
            xmlns:cim="%s" xmlns:md="%s">
          <md:FullModel rdf:about="%s">%s</md:FullModel>
          %s
        </rdf:RDF>
        """.formatted(CIM, NS_MD, id, profiles, body));
  }

  private CimDatasetGraph parse(String xml) {
    return parser.parseCimModel(new StringReader(xml));
  }

  private CimDatasetGraph writeAndRead(CimDatasetGraph model) {
    var out = new StringWriter();
    var writer = new CimXmlWriter();
    var registry = parser.getCimProfileRegistry();
    if (registry.getRegisteredProfiles().isEmpty()) {
      writer.writeCimModel(out, model, false);
    } else {
      writer.writeRdfIdAwareCimModel(out, model, false, registry);
    }
    var read = parse(out.toString());
    assertGraph(model.getModelHeader(), read.getModelHeader());
    return read;
  }

  private static void assertGraph(Graph expected, Graph actual) {
    assertEquals(expected.size(), actual.size());
    var missing = expected.stream().filter(t -> !actual.contains(t)).findFirst();
    assertTrue("Missing statement: " + missing, missing.isEmpty());
  }

  private static Set<Triple> metadata(CimDatasetGraph model) {
    return model.getModelHeader().stream().filter(t -> !Set.of(
        RDF.type.asNode(), CREATED, PREDICATE_SUPERSEDES).contains(t.getPredicate()))
        .collect(Collectors.toSet());
  }

  private CimDatasetGraph roundTrip(CimDatasetGraph base, CimDatasetGraph target) {
    var start = Instant.now();
    var difference = models.difference(base, target);
    assertTrue(difference.isDifferenceModel());
    assertTrue(difference.getPreconditions().isEmpty());
    var read = writeAndRead(difference);
    assertGraph(difference.getForwardDifferences(), read.getForwardDifferences());
    assertGraph(difference.getReverseDifferences(), read.getReverseDifferences());
    var full = models.apply(base, read);
    assertTrue(full.isFullModel());
    for (var model : new CimDatasetGraph[] {read, full}) {
      var header = model.getModelHeader();
      assertEquals(target.getModelHeader().getModel(), header.getModel());
      assertEquals(Set.of(base.getModelHeader().getModel()), header.getSupersedes());
      assertEquals(metadata(target), metadata(model));
      var dates = header.stream(header.getModel(), CREATED, Node.ANY).toList();
      assertEquals(1, dates.size());
      assertFalse(Instant.parse(dates.getFirst().getObject().getLiteralLexicalForm())
          .isBefore(start));
    }
    assertGraph(target.getBody(), full.getBody());
    assertGraph(target.getBody(), writeAndRead(full).getBody());
    return difference;
  }

  @Test
  public void changesValuesAndReferencesAndDeletesWholeObjects() {
    var before = """
        <cim:Breaker rdf:ID="%s">
          <cim:IdentifiedObject.name>old</cim:IdentifiedObject.name>
          <cim:IdentifiedObject.aliasName>a</cim:IdentifiedObject.aliasName>
          <cim:IdentifiedObject.aliasName>b</cim:IdentifiedObject.aliasName>
          <cim:Equipment.EquipmentContainer rdf:resource="#%s"/>
        </cim:Breaker>
        <cim:Bay rdf:ID="%s"><cim:IdentifiedObject.name>Bay</cim:IdentifiedObject.name></cim:Bay>
        """.formatted(OBJECT, OTHER, OTHER);
    var after = """
        <cim:Breaker rdf:about="#%s">
          <cim:IdentifiedObject.name>new</cim:IdentifiedObject.name>
          <cim:IdentifiedObject.aliasName>b</cim:IdentifiedObject.aliasName>
          <cim:IdentifiedObject.description>added</cim:IdentifiedObject.description>
          <cim:Equipment.EquipmentContainer rdf:resource="#_59d72151-aa66-4317-a985-019aa1f33e46"/>
        </cim:Breaker>
        <cim:Bay rdf:ID="_59d72151-aa66-4317-a985-019aa1f33e46"/>
        """.formatted(OBJECT);
    var second = "<md:Model.profile>http://example.org/Operation</md:Model.profile>";
    var base = full(BASE, PROFILE + second, before);
    var target = full(TARGET, second + PROFILE + """
        <md:Model.DependentOn rdf:resource="urn:uuid:36b41a19-e6e3-48ca-9487-f4137bece70e"/>
        <md:Model.created>2024-01-01T00:00:00Z</md:Model.created>
        <md:Model.scenarioTime>2026-01-01T12:00:00Z</md:Model.scenarioTime>
        <md:Model.version>009</md:Model.version>
        """, after);
    var delta = roundTrip(base, target);
    assertEquals(5, delta.getReverseDifferences().size());
    assertEquals(4, delta.getForwardDifferences().size());
    assertTrue(target.getModelHeader().getSupersedes().isEmpty());
    assertGraph(full(BASE, PROFILE + second, before).getBody(), base.getBody());
    assertGraph(full(TARGET, PROFILE, after).getBody(), target.getBody());
  }

  @Test
  public void emptyDifferenceAndIndependentEdits() {
    var body = "<cim:Breaker rdf:ID=\"" + OBJECT + "\"/>";
    var base = full(BASE, PROFILE, body);
    var target = full(TARGET, PROFILE, body);
    var delta = roundTrip(base, target);
    assertTrue(delta.getReverseDifferences().isEmpty());
    assertTrue(delta.getForwardDifferences().isEmpty());
    var type = base.getBody().stream().findFirst().orElseThrow();
    delta.getPreconditions().add(type);
    var result = models.apply(base, delta);
    result.getBody().delete(type);
    result.getBody().close();
    assertTrue(base.getBody().contains(type));
    assertTrue(delta.getReverseDifferences().isEmpty());
    assertTrue(delta.getPreconditions().contains(type));
  }

  private static void rejects(String reason, Runnable operation) {
    var failure = assertThrows(IllegalArgumentException.class, operation::run);
    assertTrue(failure.getMessage(), failure.getMessage().contains(TARGET));
    assertTrue(failure.getMessage(), failure.getMessage().contains(reason));
  }

  @Test
  public void requiresExactlyOneMatchingPredecessor() {
    var base = full(BASE, PROFILE, "");
    var target = full(TARGET, PROFILE, "");
    var diff = models.difference(base, target);
    var header = diff.getModelHeader();
    var id = header.getModel();
    var baseId = base.getModelHeader().getModel();
    var wrong = NodeFactory.createURI("urn:uuid:36b41a19-e6e3-48ca-9487-f4137bece70e");
    header.add(id, PREDICATE_SUPERSEDES, wrong);
    rejects("Supersedes", () -> models.apply(base, diff));
    header.delete(id, PREDICATE_SUPERSEDES, baseId);
    rejects("Supersedes", () -> models.apply(base, diff));
    header.delete(id, PREDICATE_SUPERSEDES, wrong);
    rejects("Supersedes", () -> models.apply(base, diff));
  }

  @Test
  public void restoresBothLaterRevisionsDirectlyFromTheFirstModel() {
    var second = "urn:uuid:36b41a19-e6e3-48ca-9487-f4137bece70e";
    var link = "<md:Model.Supersedes rdf:resource=\"%s\"/>";
    var body = """
        <cim:Breaker rdf:ID="%s">
          <cim:IdentifiedObject.name>%s</cim:IdentifiedObject.name>
        </cim:Breaker>
        """;
    var first = full(BASE, PROFILE, body.formatted(OBJECT, "one"));
    var middle = full(second, PROFILE + link.formatted(BASE), body.formatted(OBJECT, "two"));
    var last = full(TARGET, PROFILE + link.formatted(second), body.formatted(OBJECT, "three"));
    roundTrip(first, middle);
    roundTrip(first, last);
    assertEquals(Set.of(NodeFactory.createURI(second)), last.getModelHeader().getSupersedes());
  }

  @Test
  public void rejectsInconsistentChanges() {
    var base = full(BASE, PROFILE, "<cim:Breaker rdf:ID=\"" + OBJECT + "\"/>");
    var diff = models.difference(base, full(TARGET, PROFILE, "<cim:Breaker rdf:ID=\"" + OBJECT + "\"/>"));
    var missing = full(TARGET, PROFILE, "<cim:Bay rdf:ID=\"" + OTHER + "\"/>")
        .getBody().stream().findFirst().orElseThrow();
    diff.getPreconditions().add(missing);
    rejects("precondition", () -> models.apply(base, diff));
    diff.getPreconditions().delete(missing);
    diff.getReverseDifferences().add(missing);
    rejects("removal", () -> models.apply(base, diff));
    diff.getReverseDifferences().delete(missing);
    diff.getForwardDifferences().add(base.getBody().stream().findFirst().orElseThrow());
    rejects("addition", () -> models.apply(base, diff));
    assertEquals(1, base.getBody().size());
  }

  @Test
  public void acceptsTheSameStatementInBothContainers() {
    var base = full(BASE, PROFILE, "<cim:Breaker rdf:ID=\"" + OBJECT + "\"/>");
    var diff = models.difference(base, full(TARGET, PROFILE, ""));
    diff.getReverseDifferences().stream().forEach(diff.getForwardDifferences()::add);
    var result = models.apply(base, writeAndRead(diff));
    assertGraph(base.getBody(), writeAndRead(result).getBody());
  }

  @Test
  public void keepsReferencesWhenAnObjectMovesToAnotherFile() {
    var base = full(BASE, PROFILE, """
        <cim:Breaker rdf:ID="%s">
          <cim:Equipment.EquipmentContainer rdf:resource="#%s"/>
        </cim:Breaker>
        <cim:Bay rdf:ID="%s"><cim:IdentifiedObject.name>Bay</cim:IdentifiedObject.name></cim:Bay>
        """.formatted(OBJECT, OTHER, OTHER));
    var target = full(TARGET, PROFILE, """
        <cim:Breaker rdf:ID="%s">
          <cim:Equipment.EquipmentContainer rdf:resource="#%s"/>
        </cim:Breaker>
        """.formatted(OBJECT, OTHER));
    var delta = roundTrip(base, target);
    assertTrue(delta.getForwardDifferences().isEmpty());
    var reverse = delta.getReverseDifferences();
    assertEquals(2, reverse.size());
    var name = reverse.stream().filter(t -> t.getObject().isLiteral()).findFirst().orElseThrow();
    reverse.delete(name);
    rejects("rdf:type", () -> models.apply(base, delta));
  }

  @Test
  public void appliesAnExternalAdditionWithNoOtherContainers() {
    var base = full(BASE, PROFILE, "<cim:Breaker rdf:ID=\"" + OBJECT + "\"/>");
    var difference = parse("""
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:cim="%s"
            xmlns:md="%s" xmlns:dm="http://iec.ch/TC57/61970-552/DifferenceModel/1#">
          <dm:DifferenceModel rdf:about="%s">
            %s
            <md:Model.Supersedes rdf:resource="%s"/>
            <dm:forwardDifferences rdf:parseType="Statements">
              <rdf:Description rdf:about="#%s">
                <cim:IdentifiedObject.name>new</cim:IdentifiedObject.name>
              </rdf:Description>
            </dm:forwardDifferences>
          </dm:DifferenceModel>
        </rdf:RDF>
        """.formatted(CIM, NS_MD, TARGET, PROFILE, BASE, OBJECT));
    var result = models.apply(base, difference);
    assertEquals(2, result.getBody().size());
    assertGraph(result.getBody(), writeAndRead(result).getBody());
  }

  @Test
  public void preservesConflictingPrefixBindingsInBothDirections() {
    var xml = """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:cim="%s"
            xmlns:md="%s" xmlns:ext="http://example.org/one#">
          <md:FullModel rdf:about="%s">%s</md:FullModel>
          <cim:Breaker rdf:ID="%s"><ext:code>1</ext:code></cim:Breaker>
        </rdf:RDF>
        """.formatted(CIM, NS_MD, BASE, PROFILE, OBJECT);
    var delta = roundTrip(parse(xml), parse(xml.replace(BASE, TARGET).replace("/one#", "/two#")));
    assertEquals(1, delta.getReverseDifferences().size());
    assertEquals(1, delta.getForwardDifferences().size());
    var defaults = xml.replace("xmlns:ext=", "xmlns=").replace("ext:code", "code");
    roundTrip(parse(defaults), parse(defaults.replace(BASE, TARGET).replace("/one#", "/two#")));
  }

  @Test
  public void rejectsIncompatibleHeadersAndLossyBodies() {
    var base = full(BASE, PROFILE, "");
    rejects("profiles", () -> models.difference(base, full(TARGET, PROFILE.replace("EQ", "SSH"), "")));
    var duplicate = full(TARGET, PROFILE, "");
    rejects("same model ID", () -> models.difference(duplicate, full(TARGET, PROFILE, "")));
    var nested = full(TARGET, PROFILE, """
        <cim:Breaker rdf:ID="%s"><cim:Breaker.value><cim:Compound/></cim:Breaker.value></cim:Breaker>
        """.formatted(OBJECT));
    rejects("anonymous", () -> models.difference(base, nested));
    var delta = models.difference(base, full(TARGET, PROFILE, ""));
    nested.getBody().stream().forEach(delta.getForwardDifferences()::add);
    rejects("anonymous", () -> models.apply(base, delta));
    var typed = full(TARGET, PROFILE, """
        <cim:Breaker rdf:ID="%s">
          <cim:Breaker.value rdf:datatype="http://www.w3.org/2001/XMLSchema#int">5</cim:Breaker.value>
        </cim:Breaker>
        """.formatted(OBJECT));
    rejects("datatype", () -> models.difference(base, typed));
  }

  @Test
  public void rejectsLossyResourceAndLanguageValues() {
    var base = full(BASE, PROFILE, "");
    var target = full(TARGET, PROFILE, "<cim:Breaker rdf:ID=\"" + OBJECT + "\"/>");
    var graph = target.getBody();
    var subject = graph.stream().findFirst().orElseThrow().getSubject();
    var property = NodeFactory.createURI(CIM + "IdentifiedObject.name");
    graph.add(subject, property, NodeFactory.createURI("relative"));
    rejects("relative IRI", () -> models.difference(base, target));
    graph.remove(subject, property, Node.ANY);
    graph.add(subject, property, NodeFactory.createURI("http://example.org/a/../b"));
    rejects("IRI changes on resolution", () -> models.difference(base, target));
    graph.remove(subject, property, Node.ANY);
    graph.add(subject, property, NodeFactory.createLiteralLang("name", "en"));
    rejects("datatype", () -> models.difference(base, target));
  }

  @Test
  public void standardRdfXmlReaderResolvesHeaderLinksToTheOriginalModelIds() {
    var base = full(BASE, PROFILE, "");
    var dependency = "urn:uuid:36b41a19-e6e3-48ca-9487-f4137bece70e";
    var target = full(TARGET, PROFILE + "<md:Model.DependentOn rdf:resource=\""
        + dependency + "\"/>", "");
    var out = new StringWriter();
    new CimXmlWriter().writeCimModel(out, models.difference(base, target), false);
    var graph = RDFParser.fromString(out.toString(), Lang.RDFXML).toGraph();
    var id = target.getModelHeader().getModel();
    assertTrue(graph.contains(id, PREDICATE_SUPERSEDES, base.getModelHeader().getModel()));
    assertTrue(graph.contains(id, NodeFactory.createURI(NS_MD + "Model.DependentOn"),
        NodeFactory.createURI(dependency)));
  }

  @Test
  public void headerAttributesStayTextWithAndWithoutHeaderProfile() throws IOException {
    var authority = "<md:Model.modelingAuthoritySet>http://example.org/mas</md:Model.modelingAuthoritySet>";
    var attributes = PROFILE + authority;
    var plain = full(BASE, attributes, "");
    var withoutSchema = new CimXmlParser(ErrorHandlerFactory.errorHandlerNoWarnings);
    registerHeader();
    var typed = full(BASE, attributes, "");
    for (var input : new CimDatasetGraph[] {plain, typed}) {
      var out = new StringWriter();
      new CimXmlWriter().writeCimModel(out, input, false);
      var xml = out.toString();
      assertTrue(xml, xml.contains(PROFILE));
      assertTrue(xml, xml.contains(authority));
      assertGraph(typed.getModelHeader(), parse(xml).getModelHeader());
      assertGraph(plain.getModelHeader(),
          withoutSchema.parseCimModel(new StringReader(xml)).getModelHeader());
    }
    var diff = models.difference(typed, full(TARGET, attributes, ""));
    var written = new StringWriter();
    new CimXmlWriter().writeRdfIdAwareCimModel(written, diff, false, parser.getCimProfileRegistry());
    var read = withoutSchema.parseCimModel(new StringReader(written.toString()));
    new CimDifferenceModels(withoutSchema.getCimProfileRegistry()).apply(plain, read);
  }

  @Test
  public void emptyVersionRoundTripsOnlyAsAnEmptyString() throws IOException {
    registerHeader();
    var base = full(BASE, PROFILE, "");
    var target = full(TARGET, PROFILE + "<md:Model.version/>", "");
    roundTrip(base, target);
    var header = target.getModelHeader();
    var version = NodeFactory.createURI(NS_MD + "Model.version");
    header.remove(header.getModel(), version, Node.ANY);
    header.add(header.getModel(), version, NodeFactory.createLiteralString("1"));
    rejects("datatype", () -> models.difference(base, target));
  }

  @Test
  public void checksAuthorityIrisBeforeWritingWithoutTrimming() throws IOException {
    registerHeader();
    var authority = "<md:Model.modelingAuthoritySet>%s</md:Model.modelingAuthoritySet>";
    var valid = PROFILE + authority.formatted("https://example.org/Netz/Übertragung?area=1#west");
    var base = full(BASE, valid, "");
    roundTrip(base, full(TARGET, valid, ""));
    var bad = full(TARGET, PROFILE + authority.formatted(" http://belgovia.bo/CGMES"), "");
    var failure = assertThrows(IllegalArgumentException.class, () -> models.difference(base, bad));
    assertTrue(failure.getMessage(), failure.getMessage().contains(TARGET));
    assertTrue(failure.getMessage(), failure.getMessage().contains("Model.modelingAuthoritySet"));
    assertTrue(failure.getMessage(), failure.getMessage().contains("invalid IRI"));
  }

  private void registerHeader() throws IOException {
    var header = PROFILES.resolve("cgmes3.0/CGMES/RDFS/61970-600-2_Header-AP-Voc-RDFS2020.rdf");
    assumeTrue(Files.isRegularFile(header));
    parser.parseAndRegisterCimProfile(header);
  }

  @Test
  public void cgmes2415PreservesNumericLexicalChanges() throws IOException {
    var rdfs = PROFILES.resolve("cgmes2.4/CGMES/Original/RDFS");
    assumeTrue(Files.isDirectory(rdfs));
    parser.parseAndRegisterCimProfile(rdfs.resolve("FileHeader.rdf"));
    parser.parseAndRegisterCimProfile(rdfs.resolve(
        "SteadyStateHypothesisProfileRDFSAugmented-v2_4_15-4Sep2020.rdf"));
    var xml = """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
            xmlns:cim="http://iec.ch/TC57/2013/CIM-schema-cim16#" xmlns:md="%s">
          <md:FullModel rdf:about="%s">
            <md:Model.profile>http://entsoe.eu/CIM/SteadyStateHypothesis/1/1</md:Model.profile>
          </md:FullModel>
          <cim:EnergyConsumer rdf:about="#%s">
            <cim:EnergyConsumer.p>1.0</cim:EnergyConsumer.p>
          </cim:EnergyConsumer>
        </rdf:RDF>
        """.formatted(NS_MD, BASE, OBJECT);
    var base = parse(xml);
    var target = parse(xml.replace(BASE, TARGET).replace(">1.0<", ">1.00<"));
    var delta = roundTrip(base, target);
    assertEquals(1, delta.getReverseDifferences().size());
    assertEquals(1, delta.getForwardDifferences().size());
    var value = delta.getForwardDifferences().stream().findFirst().orElseThrow().getObject();
    assertEquals("1.00", value.getLiteralLexicalForm());
    assertEquals("http://www.w3.org/2001/XMLSchema#float", value.getLiteralDatatypeURI());

    var byValue = withValueEquality(base);
    var change = models.difference(byValue, withValueEquality(target));
    assertGraph(delta.getForwardDifferences(), change.getForwardDifferences());
    assertGraph(delta.getReverseDifferences(), change.getReverseDifferences());
    rejects("addition", () -> models.apply(byValue, change));
    var added = change.getForwardDifferences().stream().findFirst().orElseThrow();
    change.getPreconditions().add(added);
    rejects("precondition", () -> models.apply(byValue, change));
    change.getPreconditions().clear();
    change.getReverseDifferences().add(added);
    rejects("removal", () -> models.apply(byValue, change));
  }

  private static CimDatasetGraph withValueEquality(CimDatasetGraph input) {
    var body = ModelFactory.createDefaultModel().getGraph();
    input.getBody().stream().forEach(body::add);
    var result = new LinkedCimDatasetGraph(body);
    result.addGraph(TYPE_FULL_MODEL, input.getModelHeader());
    return result;
  }

  @Test
  public void portheimRevisionKeepsTheNewAuthoritySet() throws IOException {
    var grid = Path.of("../cimxml-cli/testing/entsoe/ReliCapGrid/Instance");
    assumeTrue(Files.isDirectory(grid));
    registerHeader();
    parser.parseAndRegisterCimProfile(PROFILES.resolve(
        "cgmes3.0/CGMES/RDFS/61970-600-2_SteadyStateHypothesis-AP-Voc-RDFS2020.rdf"));
    var base = parser.parseCimModel(grid.resolve(
        "Portheim/Grid/cimxml/20241223T0642Z_2D_Portheim_SSH_1.xml"));
    var target = parser.parseCimModel(grid.resolve(
        "Jotunheim/ChangeSet/cimxml/20241223T0642Z_2D_Portheim_SSH_2.xml"));
    var delta = roundTrip(base, target);
    assertTrue(delta.getForwardDifferences().isEmpty());
    assertEquals(2, delta.getReverseDifferences().size());
    assertTrue(delta.getModelHeader().contains(Node.ANY,
        NodeFactory.createURI(NS_MD + "Model.modelingAuthoritySet"),
        NodeFactory.createURI("http://portheim.ph/CGMES")));
  }

  @Test
  public void cgmes30ReliCapGridEquipmentAndSteadyState() throws IOException {
    var rdfs = PROFILES.resolve("cgmes3.0/CGMES/RDFS");
    var grid = Path.of("../cimxml-cli/testing/entsoe/ReliCapGrid/Instance/Espheim/Grid/cimxml");
    assumeTrue(Files.isDirectory(grid) && Files.isDirectory(rdfs));
    for (var profile : Set.of("Header", "Equipment", "SteadyStateHypothesis")) {
      parser.parseAndRegisterCimProfile(rdfs.resolve("61970-600-2_" + profile
          + "-AP-Voc-RDFS2020.rdf"));
    }
    roundTripFile(grid.resolve("20220615T2230Z__Espheim_EQ_1.xml"),
        "<cim:ACLineSegment.r>3.20602<", "<cim:ACLineSegment.r>3.5<");
    roundTripFile(grid.resolve("20220615T2230Z_2D_Espheim_SSH_1.xml"),
        "<cim:Switch.open>false<", "<cim:Switch.open>true<");
  }

  private void roundTripFile(Path file, String before, String after) throws IOException {
    var xml = Files.readString(file);
    var base = parse(xml);
    var target = parse(xml.replace(base.getModelHeader().getModel().getURI(), TARGET)
        .replaceFirst(java.util.regex.Pattern.quote(before), after));
    var delta = roundTrip(base, target);
    assertEquals(1, delta.getForwardDifferences().size());
    assertEquals(1, delta.getReverseDifferences().size());
  }
}
