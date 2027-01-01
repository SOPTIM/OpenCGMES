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
 * A template directive that could not be expanded — a missing template file, an unmapped graph
 * placeholder, an include cycle, a malformed parameter.
 *
 * @param start start offset of the offending directive in the source document; for a directive
 *     inside an included template, the document's top-level {@code {{include:...}}} that pulled it
 *     in.
 * @param end end offset (exclusive) of that directive.
 * @param message what went wrong; names the template and line when the directive is inside one.
 */
public record TemplateProblem(int start, int end, String message) {}
