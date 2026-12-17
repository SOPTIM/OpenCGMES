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

package de.soptim.opencgmes.cimvocabcheck.lsp;

import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationCode;
import de.soptim.opencgmes.cimvocabcheck.core.template.LineIndex;
import de.soptim.opencgmes.cimvocabcheck.core.template.QueryTemplates;
import de.soptim.opencgmes.cimvocabcheck.core.template.SourceRange;
import de.soptim.opencgmes.cimvocabcheck.core.template.TemplateExpansion;
import de.soptim.opencgmes.cimvocabcheck.core.template.TemplateOrigin;
import de.soptim.opencgmes.cimvocabcheck.core.template.TemplateProblem;
import de.soptim.opencgmes.cimvocabcheck.lsp.template.TemplatesConfigLoader;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticRelatedInformation;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

/**
 * A SPARQL document prepared for validation: its query templates expanded (see {@link
 * QueryTemplates}), so the validator sees the query that actually runs, and the resulting
 * diagnostics mapped back onto the text the user wrote.
 *
 * <p>A finding in included text is reported on the {@code {{include:...}}} directive that pulled it
 * in, naming the template position in its message and as related information. A directive that
 * cannot be expanded becomes a {@value #TEMPLATE_ERROR} error on the directive.
 *
 * <p>When the project configures templates, a stand-alone SPARQL file that is not a complete query
 * — a template fragment — is validated on its own (see {@link QueryTemplates#expandTemplateFile});
 * checks that depend on the query around the fragment are then not reported.
 */
final class TemplatedDocument {

  /** Diagnostic code of a directive that cannot be expanded. */
  static final String TEMPLATE_ERROR = "TEMPLATE_ERROR";

  /** Checks whose findings depend on the query a fragment is included in. */
  private static final Set<SparqlValidationCode> CONTEXT_DEPENDENT =
      EnumSet.of(
          SparqlValidationCode.PROPERTY_MAY_BE_ABSENT,
          SparqlValidationCode.QUERY_IMPLIED_TYPE,
          SparqlValidationCode.PROJECTED_VARIABLE_UNBOUND,
          SparqlValidationCode.UNUSED_VARIABLE);

  private final TemplateExpansion expansion;
  private final LineIndex sourceLines;
  private final LineIndex expandedLines;

  private TemplatedDocument(TemplateExpansion expansion) {
    this.expansion = expansion;
    this.sourceLines = new LineIndex(expansion.source());
    this.expandedLines = expansion.changed() ? new LineIndex(expansion.text()) : sourceLines;
  }

  /**
   * Prepares the SPARQL document {@code uri} with content {@code text} for validation. The config
   * is only consulted when the text contains a directive or the document is a stand-alone file that
   * may be a template fragment.
   */
  static TemplatedDocument forValidation(String uri, String text) {
    boolean directives = QueryTemplates.containsDirective(text);
    boolean standalone = !DocumentUris.isNotebookCell(uri);
    if (!directives && !standalone) {
      return new TemplatedDocument(TemplateExpansion.unchanged(text));
    }
    QueryTemplates templates = TemplatesConfigLoader.forDirectory(DocumentUris.dir(uri));
    if (standalone && templates.configured()) {
      return new TemplatedDocument(templates.expandTemplateFile(text));
    }
    return new TemplatedDocument(templates.expand(text));
  }

  /**
   * The text whose {@code PREFIX} declarations apply to the document — the expanded query, since
   * prefixes are often declared in an included template.
   */
  static String prefixSource(String uri, String text) {
    if (!QueryTemplates.containsDirective(text)) {
      return text;
    }
    return TemplatesConfigLoader.forDirectory(DocumentUris.dir(uri)).expand(text).text();
  }

  /** The query to validate. */
  String text() {
    return expansion.text();
  }

  /** Whether findings of {@code code} are reported for this document. */
  boolean reports(SparqlValidationCode code) {
    return !expansion.fragment() || !CONTEXT_DEPENDENT.contains(code);
  }

  /**
   * Maps diagnostics computed on {@link #text()} onto the document and adds one {@value
   * #TEMPLATE_ERROR} per directive that could not be expanded. A finding on such a directive (its
   * placeholder IRI, say) is dropped in favour of the template error.
   */
  List<Diagnostic> toDocument(List<Diagnostic> diagnostics) {
    if (!expansion.changed()) {
      return diagnostics;
    }
    List<Diagnostic> mapped = new ArrayList<>();
    for (Diagnostic d : diagnostics) {
      Diagnostic m = map(d);
      if (m != null) {
        mapped.add(m);
      }
    }
    for (TemplateProblem p : expansion.problems()) {
      Diagnostic d =
          new Diagnostic(
              range(p.start(), p.end()), p.message(), DiagnosticSeverity.Error, "cimvocabcheck");
      d.setCode(Either.forLeft(TEMPLATE_ERROR));
      mapped.add(d);
    }
    return mapped;
  }

  /** Maps one diagnostic, or returns {@code null} when it falls on a broken directive. */
  private Diagnostic map(Diagnostic d) {
    Range r = d.getRange();
    int start = expandedLines.offset(r.getStart().getLine(), r.getStart().getCharacter());
    int end = expandedLines.offset(r.getEnd().getLine(), r.getEnd().getCharacter());
    SourceRange source = expansion.toSource(start, end);
    for (TemplateProblem p : expansion.problems()) {
      if (source.start() >= p.start() && source.end() <= p.end()) {
        return null;
      }
    }
    Diagnostic m = new Diagnostic();
    m.setRange(range(source.start(), source.end()));
    m.setMessage(d.getMessage());
    m.setSeverity(d.getSeverity());
    m.setSource(d.getSource());
    m.setCode(d.getCode());
    TemplateOrigin origin = source.origin();
    if (origin != null && d.getMessage().isLeft()) {
      String where = origin.template() + ":" + origin.line() + ":" + origin.column();
      m.setMessage(d.getMessage().getLeft() + " [in template " + where + "]");
      int column = origin.column() - 1;
      int length = Math.max(1, Math.min(end - start, 200));
      Range inTemplate =
          new Range(
              new Position(origin.line() - 1, column),
              new Position(origin.line() - 1, column + length));
      m.setRelatedInformation(
          List.of(
              new DiagnosticRelatedInformation(
                  new Location(origin.file().toUri().toString(), inTemplate),
                  "Included from " + origin.template())));
    }
    return m;
  }

  private Range range(int start, int end) {
    return new Range(position(start), position(Math.max(start, end)));
  }

  private Position position(int offset) {
    return new Position(sourceLines.line(offset), sourceLines.column(offset));
  }
}
