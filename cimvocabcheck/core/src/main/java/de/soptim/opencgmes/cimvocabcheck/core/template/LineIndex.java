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

import java.util.Arrays;

/**
 * Converts between character offsets in a text and 0-based line/column positions — the coordinate
 * system of LSP positions (columns count UTF-16 code units, which is what Java {@code char}s are).
 * Lines end at {@code '\n'}; a preceding {@code '\r'} counts as part of the line.
 */
public final class LineIndex {

  private final int[] lineStarts;
  private final int length;

  /** Indexes the line starts of {@code text}. */
  public LineIndex(String text) {
    int[] starts = new int[16];
    int count = 1;
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) == '\n') {
        if (count == starts.length) {
          starts = Arrays.copyOf(starts, count * 2);
        }
        starts[count++] = i + 1;
      }
    }
    this.lineStarts = Arrays.copyOf(starts, count);
    this.length = text.length();
  }

  /** The number of lines; an empty text has one (empty) line. */
  public int lineCount() {
    return lineStarts.length;
  }

  /** The 0-based line containing {@code offset}, clamped to the text. */
  public int line(int offset) {
    int clamped = Math.max(0, Math.min(offset, length));
    int idx = Arrays.binarySearch(lineStarts, clamped);
    return idx >= 0 ? idx : -idx - 2;
  }

  /** The 0-based column of {@code offset} within its line, clamped to the text. */
  public int column(int offset) {
    int clamped = Math.max(0, Math.min(offset, length));
    return clamped - lineStarts[line(clamped)];
  }

  /**
   * The offset of a 0-based line/column position. Out-of-range positions are clamped: the line to
   * the text's lines, the column to the line's length (its {@code '\n'} excluded).
   */
  public int offset(int line, int column) {
    int l = Math.max(0, Math.min(line, lineStarts.length - 1));
    int start = lineStarts[l];
    int end = l + 1 < lineStarts.length ? lineStarts[l + 1] - 1 : length;
    return start + Math.max(0, Math.min(column, end - start));
  }
}
