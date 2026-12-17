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

/**
 * The range of the source document a range of expanded text maps back to (see {@link
 * TemplateExpansion#toSource}). Text copied from the document maps exactly; text produced by a
 * directive maps to the whole directive — for included text, the document's top-level {@code
 * {{include:...}}}.
 *
 * @param start start offset in the source document.
 * @param end end offset (exclusive) in the source document; never before {@code start}.
 * @param origin the position inside the included template the text came from, or {@code null} when
 *     it did not come from a template.
 */
public record SourceRange(int start, int end, TemplateOrigin origin) {}
