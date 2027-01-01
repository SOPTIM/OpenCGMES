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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Accumulates expanded text together with its source map: a list of contiguous {@link Segment}s,
 * each recording which part of the document (and, for included text, of which template) it came
 * from.
 */
final class ExpansionBuilder {

  /**
   * An included template file.
   *
   * @param path the path as written in the include directive.
   * @param file the resolved file.
   * @param content the file's content, without byte-order mark and final line break.
   * @param lines the line index of {@code content}.
   */
  record TemplateFile(String path, Path file, String content, LineIndex lines) {}

  /**
   * Where the text being copied comes from.
   *
   * @param template the included template, or {@code null} for the document itself.
   * @param topStart start offset in the document of the top-level directive that pulled the
   *     template in (unused for the document).
   * @param topEnd end offset of that directive.
   * @param indent the indentation inserted after each line break of the template's text, so its
   *     lines line up with the directive.
   */
  record Frame(TemplateFile template, int topStart, int topEnd, String indent) {

    static final Frame DOCUMENT = new Frame(null, 0, 0, "");
  }

  /**
   * A run {@code [start, end)} of the expanded text and its origin.
   *
   * @param start start offset in the expanded text.
   * @param end end offset (exclusive) in the expanded text.
   * @param docStart start of the document range the run maps to.
   * @param docEnd end of the document range the run maps to.
   * @param docExact whether the run is a verbatim copy of {@code [docStart, docEnd)}; otherwise
   *     every offset of the run maps to that whole range (a directive).
   * @param template the innermost template the run came from, or {@code null}.
   * @param templateOffset the offset in the template's text the run starts at.
   * @param templateExact whether the run is a verbatim copy of the template's text.
   */
  record Segment(
      int start,
      int end,
      int docStart,
      int docEnd,
      boolean docExact,
      TemplateFile template,
      int templateOffset,
      boolean templateExact) {}

  private final StringBuilder text = new StringBuilder();
  private final List<Segment> segments = new ArrayList<>();
  private Segment overflow;

  String text() {
    return text.toString();
  }

  /** The first text that no longer fitted, or {@code null}; nothing is inserted after it. */
  Segment overflow() {
    return overflow;
  }

  List<Segment> segments() {
    return List.copyOf(segments);
  }

  /**
   * Copies {@code src[from, to)} verbatim. Inside a template, line breaks are followed by the
   * frame's indentation unless {@code indentable} is false (a multi-line string literal, whose
   * value must not change).
   */
  void copy(String src, int from, int to, Frame frame, boolean indentable) {
    if (from >= to) {
      return;
    }
    if (frame.template() == null) {
      add(src.substring(from, to), new Segment(0, 0, from, to, true, null, 0, false));
      return;
    }
    int pos = from;
    while (pos < to) {
      int nl = indentable && !frame.indent().isEmpty() ? src.indexOf('\n', pos) : -1;
      if (nl < 0 || nl >= to) {
        addTemplateText(src, pos, to, frame);
        return;
      }
      addTemplateText(src, pos, nl + 1, frame);
      pos = nl + 1;
      if (pos < src.length() && src.charAt(pos) != '\n' && src.charAt(pos) != '\r') {
        insert(frame.indent(), frame, pos, pos);
      }
    }
  }

  /**
   * Appends text a directive produced in place of {@code src[srcFrom, srcTo)}: a graph IRI, a
   * substituted variable, a line break.
   */
  void insert(String value, Frame frame, int srcFrom, int srcTo) {
    if (frame.template() == null) {
      addLimited(value, new Segment(0, 0, srcFrom, srcTo, false, null, 0, false));
    } else {
      addLimited(
          value,
          new Segment(
              0, 0, frame.topStart(), frame.topEnd(), false, frame.template(), srcFrom, false));
    }
  }

  /** Appends synthetic text that maps to the single document offset {@code docOffset}. */
  void insertAt(String value, int docOffset) {
    add(value, new Segment(0, 0, docOffset, docOffset, false, null, 0, false));
  }

  /** Copies {@code expanded[from, to)} of another expansion together with its source map. */
  void copySegments(String expanded, List<Segment> source, int from, int to) {
    for (Segment s : source) {
      int cutStart = Math.max(s.start(), from);
      int cutEnd = Math.min(s.end(), to);
      if (cutStart >= cutEnd) {
        continue;
      }
      int shift = cutStart - s.start();
      int docStart = s.docExact() ? s.docStart() + shift : s.docStart();
      int docEnd = s.docExact() ? docStart + cutEnd - cutStart : s.docEnd();
      int templateOffset = s.templateExact() ? s.templateOffset() + shift : s.templateOffset();
      add(
          expanded.substring(cutStart, cutEnd),
          new Segment(
              0,
              0,
              docStart,
              docEnd,
              s.docExact(),
              s.template(),
              templateOffset,
              s.templateExact()));
    }
  }

  private void addTemplateText(String src, int from, int to, Frame frame) {
    addLimited(
        src.substring(from, to),
        new Segment(0, 0, frame.topStart(), frame.topEnd(), false, frame.template(), from, true));
  }

  /** Appends text the document does not contain itself, up to {@link QueryTemplates#MAX_LENGTH}. */
  private void addLimited(String value, Segment origin) {
    if (overflow == null && text.length() + value.length() > QueryTemplates.MAX_LENGTH) {
      overflow = origin;
    }
    if (overflow == null) {
      add(value, origin);
    }
  }

  /** Appends {@code value} with the origin of {@code origin}, merging contiguous verbatim runs. */
  private void add(String value, Segment origin) {
    if (value.isEmpty()) {
      return;
    }
    int start = text.length();
    int end = start + value.length();
    text.append(value);
    if (!segments.isEmpty()) {
      Segment prev = segments.get(segments.size() - 1);
      if (continues(prev, origin)) {
        segments.set(
            segments.size() - 1,
            new Segment(
                prev.start(),
                end,
                prev.docStart(),
                prev.docExact() ? origin.docEnd() : prev.docEnd(),
                prev.docExact(),
                prev.template(),
                prev.templateOffset(),
                prev.templateExact()));
        return;
      }
    }
    segments.add(
        new Segment(
            start,
            end,
            origin.docStart(),
            origin.docEnd(),
            origin.docExact(),
            origin.template(),
            origin.templateOffset(),
            origin.templateExact()));
  }

  /** Whether {@code next} is the verbatim continuation of {@code prev}'s source text. */
  private static boolean continues(Segment prev, Segment next) {
    if (prev.docExact() && next.docExact()) {
      return prev.docEnd() == next.docStart();
    }
    return !prev.docExact()
        && !next.docExact()
        && prev.templateExact()
        && next.templateExact()
        && prev.template() == next.template()
        && prev.docStart() == next.docStart()
        && prev.docEnd() == next.docEnd()
        && prev.templateOffset() + prev.end() - prev.start() == next.templateOffset();
  }
}
