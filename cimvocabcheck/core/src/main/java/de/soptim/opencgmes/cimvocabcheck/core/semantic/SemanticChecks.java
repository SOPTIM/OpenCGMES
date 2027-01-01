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

package de.soptim.opencgmes.cimvocabcheck.core.semantic;

import de.soptim.opencgmes.cimvocabcheck.core.SourceLocator;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationAnnotation;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationCode;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationSeverity;
import de.soptim.opencgmes.cimvocabcheck.core.VersionIri;
import de.soptim.opencgmes.cimvocabcheck.core.analysis.PathChainReference;
import de.soptim.opencgmes.cimvocabcheck.core.analysis.SparqlQueryAnalysis;
import de.soptim.opencgmes.cimvocabcheck.core.analysis.TriplePatternReference;
import de.soptim.opencgmes.cimvocabcheck.core.schema.SchemaIndex;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;
import org.apache.jena.graph.Node;
import org.apache.jena.shared.PrefixMapping;
import org.apache.jena.sys.JenaSystem;
import org.apache.jena.vocabulary.RDF;

/**
 * Domain/range, datatype, and path-chain checks. Each check is independent and emits its own
 * annotations; nothing here decides validation outcome by itself.
 *
 * <h2>What gets reported</h2>
 *
 * <ul>
 *   <li><b>{@link SparqlValidationCode#PROPERTY_NOT_ALLOWED_FOR_CLASS} (ERROR)</b> — a triple uses
 *       a property whose {@code rdfs:domain} doesn't match the subject's declared class (modulo
 *       {@code rdfs:subClassOf}).
 *   <li><b>{@link SparqlValidationCode#QUERY_IMPLIED_TYPE} (INFO)</b> — a variable subject has no
 *       explicit {@code rdf:type} but its lone property usage implies exactly one domain class.
 *   <li><b>{@link SparqlValidationCode#DATATYPE_MISMATCH} (WARN)</b> — a literal object's datatype
 *       is incompatible with the property's {@code rdfs:range}.
 *   <li><b>{@link SparqlValidationCode#PROPERTY_NOT_ALLOWED_FOR_CLASS} (ERROR)</b> on path chains —
 *       adjacent segments of a {@code p1/p2/…} chain where no class can be both in the range of the
 *       first and in the domain of the second.
 * </ul>
 *
 * <h2>Lenience policy</h2>
 *
 * <p>Checks bail out (no annotation) whenever the schema is silent — empty domain set, empty range
 * set, no inferred subject type. Better silent than wrong on incomplete profiles.
 */
public final class SemanticChecks {

  static {
    // Jena 6 lazy init NPEs re-entrantly if a vocabulary constant is the first Jena class
    // touched; force a full init before the static Node constants below resolve.
    JenaSystem.init();
  }

  private static final Node RDF_TYPE = RDF.type.asNode();
  private static final String XSD_NS = "http://www.w3.org/2001/XMLSchema#";
  private static final String RDF_LANG_STRING = RDF.langString.getURI();
  private static final String XSD_STRING = XSD_NS + "string";

  private SemanticChecks() {}

  /** Runs all semantic checks over {@code analysis} and returns the resulting annotations. */
  public static List<SparqlValidationAnnotation> run(
      SparqlQueryAnalysis analysis,
      SchemaIndex schemaIndex,
      Function<Node, Collection<VersionIri>> scopeResolver) {
    return run(analysis.triples(), analysis.pathChains(), schemaIndex, scopeResolver, null, null);
  }

  /**
   * Checks with source-location hints. The optional {@code originalQuery} and {@code prefixes} are
   * forwarded to {@link de.soptim.opencgmes.cimvocabcheck.core .SourceLocator} so emitted
   * annotations carry {@code line}/{@code column} when the offending term can be found in the
   * original text.
   */
  public static List<SparqlValidationAnnotation> run(
      SparqlQueryAnalysis analysis,
      SchemaIndex schemaIndex,
      Function<Node, Collection<VersionIri>> scopeResolver,
      String originalQuery,
      PrefixMapping prefixes) {
    return run(
        analysis.triples(),
        analysis.pathChains(),
        schemaIndex,
        scopeResolver,
        originalQuery,
        prefixes);
  }

  /**
   * Checks on raw triple and path-chain collections. Used for both query and SPARQL Update
   * analyses.
   */
  public static List<SparqlValidationAnnotation> run(
      List<TriplePatternReference> triples,
      List<PathChainReference> pathChains,
      SchemaIndex schemaIndex,
      Function<Node, Collection<VersionIri>> scopeResolver,
      String originalText,
      PrefixMapping prefixes) {

    var ctx = new Ctx(schemaIndex, scopeResolver, originalText, prefixes);
    var annotations = new ArrayList<SparqlValidationAnnotation>();
    Map<Integer, Map<Node, Set<Node>>> scopedTypes = SubjectTypeInference.inferScoped(triples);
    Set<Node> dynamicallyTyped = SubjectTypeInference.subjectsWithVariableType(triples);

    for (TriplePatternReference t : triples) {
      Node s = t.triple().getSubject();
      Node p = t.triple().getPredicate();
      Node o = t.triple().getObject();

      if (!p.isURI() || RDF_TYPE.equals(p)) {
        continue;
      }

      Collection<VersionIri> scope = scopeResolver.apply(t.graph());
      Set<Node> domains = schemaIndex.domainsOf(p, scope);
      Set<Node> ranges = schemaIndex.rangesOf(p, scope);

      Set<Node> declared = SubjectTypeInference.typesFor(s, t.scopeChain(), scopedTypes);
      checkDomain(
          annotations,
          ctx,
          scope,
          declared,
          s,
          p,
          t.graph(),
          domains,
          dynamicallyTyped.contains(s));
      checkLiteralRange(annotations, ctx, scope, p, o, s, t.graph(), ranges);
      checkEnumValue(annotations, ctx, scope, p, o, t.graph(), ranges);
    }

    // Property path chain checks: for each adjacent (p1, p2) pair, verify that some class can be
    // both in range(p1) and in domain(p2).
    for (PathChainReference chain : pathChains) {
      Collection<VersionIri> scope = scopeResolver.apply(chain.graph());
      List<Node> seg = chain.segments();
      for (int i = 0; i < seg.size() - 1; i++) {
        Node p1 = seg.get(i);
        Node p2 = seg.get(i + 1);
        Set<Node> r1 = schemaIndex.rangesOf(p1, scope);
        Set<Node> d2 = schemaIndex.domainsOf(p2, scope);
        if (r1.isEmpty() || d2.isEmpty()) {
          continue;
        }
        if (!shareClass(r1, d2, schemaIndex)) {
          // Prefer the occurrence of p2 nearest p1 — in a `p1/p2` chain they are written
          // adjacently, so this lands the squiggle on the right segment when p2 recurs.
          var loc = ctx.locateNear(p2, p1);
          annotations.add(
              new SparqlValidationAnnotation(
                  SparqlValidationSeverity.ERROR,
                  loc.line(),
                  loc.column(),
                  "Property path chain incompatible: range of <"
                      + p1.getURI()
                      + "> "
                      + setOfUris(r1)
                      + " does not match domain of <"
                      + p2.getURI()
                      + "> "
                      + setOfUris(d2)
                      + ".",
                  SparqlValidationCode.PROPERTY_NOT_ALLOWED_FOR_CLASS,
                  p2,
                  List.copyOf(scope),
                  List.of(),
                  chain.graph()));
        }
      }
    }

    return annotations;
  }

  /** Bundle of inputs that don't change per-annotation. Avoids passing the same 4 args around. */
  private record Ctx(
      SchemaIndex schemaIndex,
      Function<Node, Collection<VersionIri>> scopeResolver,
      String originalQuery,
      PrefixMapping prefixes) {
    /** Locates {@code term} nearest to {@code hint} (e.g. the subject of the same triple). */
    SourceLocator.Location locateNear(Node term, Node hint) {
      return SourceLocator.locateWithHint(originalQuery, term, prefixes, hint);
    }
  }

  // ---- Domain check + implied-type INFO --------------------------------------------------

  private static void checkDomain(
      List<SparqlValidationAnnotation> out,
      Ctx ctx,
      Collection<VersionIri> scope,
      Set<Node> declared,
      Node subject,
      Node property,
      Node graph,
      Set<Node> domains,
      boolean subjectDynamicallyTyped) {

    if (domains.isEmpty()) {
      return;
    }
    if (declared.isEmpty()) {
      // No explicit (URI) type → can't fault the domain. We can hint when the domain is
      // unambiguous, UNLESS the subject is typed dynamically (?s a ?var): the author has
      // already typed it (commonly via ?var rdfs:subClassOf* SomeClass), so the hint is noise.
      if (domains.size() == 1 && !subjectDynamicallyTyped) {
        Node only = domains.iterator().next();
        var loc = ctx.locateNear(property, subject);
        out.add(
            new SparqlValidationAnnotation(
                SparqlValidationSeverity.INFO,
                loc.line(),
                loc.column(),
                subjectLabel(subject)
                    + " has no explicit rdf:type, "
                    + "but its use of <"
                    + property.getURI()
                    + "> implies <"
                    + only.getURI()
                    + ">.",
                SparqlValidationCode.QUERY_IMPLIED_TYPE,
                only,
                List.copyOf(scope),
                List.of(),
                graph));
      }
      return;
    }

    for (Node t : declared) {
      for (Node d : domains) {
        if (ctx.schemaIndex().isSubClassOf(t, d, scope)) {
          return; // any match → fine
        }
      }
    }
    // No declared type is a subclass of any domain → emit error.
    var loc = ctx.locateNear(property, subject);
    out.add(
        new SparqlValidationAnnotation(
            SparqlValidationSeverity.ERROR,
            loc.line(),
            loc.column(),
            "Property <"
                + property.getURI()
                + "> is not allowed on "
                + subjectLabel(subject)
                + " typed as "
                + setOfUris(declared)
                + "; expected one of "
                + setOfUris(domains)
                + ".",
            SparqlValidationCode.PROPERTY_NOT_ALLOWED_FOR_CLASS,
            property,
            List.copyOf(scope),
            List.of(),
            graph));
  }

  // ---- Range / datatype check ------------------------------------------------------------

  private static void checkLiteralRange(
      List<SparqlValidationAnnotation> out,
      Ctx ctx,
      Collection<VersionIri> scope,
      Node property,
      Node object,
      Node subject,
      Node graph,
      Set<Node> ranges) {

    if (!object.isLiteral() || ranges.isEmpty()) {
      return;
    }

    var rangeDatatypes = new LinkedHashSet<String>();
    for (Node r : ranges) {
      if (!r.isURI()) {
        continue;
      }
      String iri = r.getURI();
      if (isDatatypeIri(iri)) {
        rangeDatatypes.add(iri);
      }
    }
    if (rangeDatatypes.isEmpty()) {
      // Class-only range: a literal is used where an IRI reference is expected.
      boolean hasClassRange =
          ranges.stream().anyMatch(r -> r.isURI() && !isDatatypeIri(r.getURI()));
      if (hasClassRange) {
        var loc = ctx.locateNear(property, subject);
        out.add(
            new SparqlValidationAnnotation(
                SparqlValidationSeverity.WARN,
                loc.line(),
                loc.column(),
                "Literal "
                    + literalLabel(object)
                    + " used for <"
                    + property.getURI()
                    + "> whose rdfs:range is a class (IRI reference expected).",
                SparqlValidationCode.DATATYPE_MISMATCH,
                property,
                List.copyOf(scope),
                List.of(),
                graph));
      }
      return;
    }

    String actual = object.getLiteralDatatypeURI();
    if (actual == null) {
      actual = XSD_STRING; // SPARQL plain literal ≈ xsd:string
    }
    for (String r : rangeDatatypes) {
      if (datatypesCompatible(actual, r)) {
        return;
      }
    }
    var loc = ctx.locateNear(property, subject);
    out.add(
        new SparqlValidationAnnotation(
            SparqlValidationSeverity.WARN,
            loc.line(),
            loc.column(),
            "Literal "
                + literalLabel(object)
                + " for <"
                + property.getURI()
                + "> has datatype <"
                + actual
                + "> but its rdfs:range is "
                + quoteIris(rangeDatatypes)
                + ".",
            SparqlValidationCode.DATATYPE_MISMATCH,
            property,
            List.copyOf(scope),
            List.of(),
            graph));
  }

  // ---- Enumeration-value check -----------------------------------------------------------

  /**
   * Flags a URI object used for a property whose {@code rdfs:range} is an enumeration but that is
   * not one of that enumeration's members — e.g. {@code cim:WindGenUnitKind.offshroe}.
   *
   * <p>Stays silent unless <em>every</em> declared range is an enumeration class with known members
   * in scope. If any range is a non-enumeration class, the object may be a legitimate instance IRI
   * the index does not track, so no annotation is emitted.
   */
  private static void checkEnumValue(
      List<SparqlValidationAnnotation> out,
      Ctx ctx,
      Collection<VersionIri> scope,
      Node property,
      Node object,
      Node graph,
      Set<Node> ranges) {

    if (!object.isURI() || ranges.isEmpty()) {
      return;
    }
    var validMembers = new LinkedHashSet<Node>();
    for (Node r : ranges) {
      Set<Node> members = ctx.schemaIndex().enumMembersOf(r, scope);
      if (members.isEmpty()) {
        return; // non-enumeration (or out-of-scope) range — be permissive
      }
      validMembers.addAll(members);
    }
    if (validMembers.contains(object)) {
      return; // a valid member of one of the expected enumerations
    }
    var loc = ctx.locateNear(object, property);
    out.add(
        new SparqlValidationAnnotation(
            SparqlValidationSeverity.ERROR,
            loc.line(),
            loc.column(),
            "<"
                + object.getURI()
                + "> is not a value of enumeration "
                + setOfUris(ranges)
                + "; expected one of "
                + setOfUris(validMembers)
                + ".",
            SparqlValidationCode.INVALID_ENUM_VALUE,
            object,
            List.copyOf(scope),
            List.of(),
            graph));
  }

  // ---- Helpers ---------------------------------------------------------------------------

  /**
   * Whether some class is, or is a subclass of, one of {@code ranges} and one of {@code domains}.
   * This holds if either is a subclass of the other: an object in the range can be an instance of
   * the subclass that has the property. The hierarchy of all profiles counts, because a profile may
   * use a class without declaring its superclasses.
   */
  private static boolean shareClass(Set<Node> ranges, Set<Node> domains, SchemaIndex idx) {
    Collection<VersionIri> all = idx.getAllProfiles();
    return Stream.of(ranges, domains, idx.allClasses())
        .flatMap(Set::stream)
        .anyMatch(
            c ->
                ranges.stream().anyMatch(r -> idx.isSubClassOf(c, r, all))
                    && domains.stream().anyMatch(d -> idx.isSubClassOf(c, d, all)));
  }

  private static boolean isDatatypeIri(String iri) {
    return iri.startsWith(XSD_NS) || RDF_LANG_STRING.equals(iri);
  }

  /**
   * Cheap compatibility table — exact match, plus the "all numerics ≈ numerics" and "all strings ≈
   * strings" buckets. Sub-byte precision distinctions are deliberately ignored; tighten if needed.
   */
  private static boolean datatypesCompatible(String a, String b) {
    if (a.equals(b)) {
      return true;
    }
    if (isStringy(a) && isStringy(b)) {
      return true;
    }
    return isNumeric(a) && isNumeric(b);
  }

  private static boolean isStringy(String iri) {
    return iri.equals(XSD_STRING)
        || iri.equals(RDF_LANG_STRING)
        || iri.equals(XSD_NS + "normalizedString")
        || iri.equals(XSD_NS + "token");
  }

  private static boolean isNumeric(String iri) {
    if (!iri.startsWith(XSD_NS)) {
      return false;
    }
    String local = iri.substring(XSD_NS.length());
    return switch (local) {
      case "byte",
          "short",
          "int",
          "integer",
          "long",
          "unsignedByte",
          "unsignedShort",
          "unsignedInt",
          "unsignedLong",
          "negativeInteger",
          "nonNegativeInteger",
          "nonPositiveInteger",
          "positiveInteger",
          "decimal",
          "float",
          "double" ->
          true;
      default -> false;
    };
  }

  private static String subjectLabel(Node s) {
    if (s.isVariable()) {
      return "Variable ?" + s.getName();
    }
    if (s.isURI()) {
      return "Constant <" + s.getURI() + ">";
    }
    return "Subject " + s;
  }

  private static String literalLabel(Node lit) {
    return "\"" + lit.getLiteralLexicalForm() + "\"";
  }

  private static String setOfUris(Collection<Node> nodes) {
    var sb = new StringBuilder("[");
    boolean first = true;
    // Sorted: these come from sets whose iteration order the JDK randomises per JVM.
    for (Node n : nodes.stream().sorted(Comparator.comparing(Node::toString)).toList()) {
      if (!first) {
        sb.append(", ");
      }
      sb.append('<').append(n.isURI() ? n.getURI() : n.toString()).append('>');
      first = false;
    }
    return sb.append(']').toString();
  }

  private static String quoteIris(Collection<String> uris) {
    var sb = new StringBuilder("[");
    boolean first = true;
    for (String u : uris.stream().sorted().toList()) {
      if (!first) {
        sb.append(", ");
      }
      sb.append('<').append(u).append('>');
      first = false;
    }
    return sb.append(']').toString();
  }
}
