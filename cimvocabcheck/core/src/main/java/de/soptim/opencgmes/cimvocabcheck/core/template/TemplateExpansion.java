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

package de.soptim.opencgmes.cimvocabcheck.core.template;

import de.soptim.opencgmes.cimvocabcheck.core.template.ExpansionBuilder.Frame;
import de.soptim.opencgmes.cimvocabcheck.core.template.ExpansionBuilder.Segment;
import java.util.List;

/**
 * The result of {@link QueryTemplates#expand}: the expanded query text, the directives that could
 * not be expanded, and a source map from the expanded text back to the document, so findings on the
 * expanded query can be reported where the user wrote it.
 */
public final class TemplateExpansion {

  /** Opens the group a {@linkplain #fragment() fragment} is wrapped in. */
  static final String FRAGMENT_OPEN = "SELECT * WHERE {\n";

  /** Closes the group a {@linkplain #fragment() fragment} is wrapped in. */
  static final String FRAGMENT_CLOSE = "\n}\n";

  private final String source;
  private final String text;
  private final List<Segment> segments;
  private final List<TemplateProblem> problems;
  private final boolean expanded;
  private final boolean fragment;

  TemplateExpansion(
      String source,
      ExpansionBuilder out,
      List<TemplateProblem> problems,
      boolean expanded,
      boolean fragment) {
    this.source = source;
    this.text = out.text();
    this.segments = out.segments();
    this.problems = List.copyOf(problems);
    this.expanded = expanded;
    this.fragment = fragment;
  }

  /** The expansion of a text without directives: the text itself, mapped one to one. */
  public static TemplateExpansion unchanged(String source) {
    ExpansionBuilder out = new ExpansionBuilder();
    out.copy(source, 0, source.length(), Frame.DOCUMENT, true);
    return new TemplateExpansion(source, out, List.of(), false, false);
  }

  /** The document text that was expanded. */
  public String source() {
    return source;
  }

  /** The expanded query text — what is validated and executed. */
  public String text() {
    return text;
  }

  /** The directives that could not be expanded; empty when the expansion is complete. */
  public List<TemplateProblem> problems() {
    return problems;
  }

  /** Whether the document contained template directives. */
  public boolean expanded() {
    return expanded;
  }

  /**
   * Whether the document is a template fragment rather than a complete query, and was wrapped as
   * {@code SELECT * WHERE { ... }} so it can be validated on its own (see {@link
   * QueryTemplates#expandTemplateFile}).
   */
  public boolean fragment() {
    return fragment;
  }

  /** Whether {@link #text()} differs from {@link #source()}. */
  public boolean changed() {
    return expanded || fragment;
  }

  /**
   * Maps the range {@code [start, end)} of the expanded text back to the document. Text copied from
   * the document maps exactly; text a directive produced maps to that directive.
   */
  public SourceRange toSource(int start, int end) {
    if (segments.isEmpty()) {
      return new SourceRange(0, 0, null);
    }
    int s = Math.max(0, Math.min(start, text.length()));
    int e = Math.max(s, Math.min(end, text.length()));
    Segment first = segmentAt(s);
    Segment last = e > s ? segmentAt(e - 1) : first;
    int docStart = first.docExact() ? first.docStart() + s - first.start() : first.docStart();
    int docEnd = last.docExact() ? last.docStart() + e - last.start() : last.docEnd();
    return new SourceRange(docStart, Math.max(docStart, docEnd), originAt(first, s));
  }

  /** Wraps the expanded text as {@code SELECT * WHERE { <body> }}, the body from {@code at}. */
  TemplateExpansion asFragment(int at) {
    ExpansionBuilder out = new ExpansionBuilder();
    out.copySegments(text, segments, 0, at);
    // Without a body the text may end in a comment, which must not swallow the wrapper.
    String open = at < text.length() ? FRAGMENT_OPEN : "\n" + FRAGMENT_OPEN;
    out.insertAt(open, toSource(at, at).start());
    out.copySegments(text, segments, at, text.length());
    out.insertAt(FRAGMENT_CLOSE, source.length());
    return new TemplateExpansion(source, out, problems, expanded, true);
  }

  /** The segment containing {@code offset}; the last segment for the end of the text. */
  private Segment segmentAt(int offset) {
    int lo = 0;
    int hi = segments.size() - 1;
    while (lo < hi) {
      int mid = (lo + hi + 1) >>> 1;
      if (segments.get(mid).start() <= offset) {
        lo = mid;
      } else {
        hi = mid - 1;
      }
    }
    return segments.get(lo);
  }

  private static TemplateOrigin originAt(Segment segment, int offset) {
    if (segment.template() == null) {
      return null;
    }
    int inTemplate =
        segment.templateOffset() + (segment.templateExact() ? offset - segment.start() : 0);
    LineIndex lines = segment.template().lines();
    return new TemplateOrigin(
        segment.template().path(),
        segment.template().file(),
        lines.line(inTemplate) + 1,
        lines.column(inTemplate) + 1);
  }
}
