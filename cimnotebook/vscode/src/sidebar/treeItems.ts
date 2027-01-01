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

/**
 * Pure label/description builders and field validators for the three configuration tree
 * views (`treeViews.ts`). Kept dependency-free of `vscode` — unlike the tree providers
 * themselves, which build `vscode.TreeItem`s and register commands — so this is the part
 * that gets node tests, mirroring `endpoint.ts` next to `endpointCommands.ts`.
 */

import { classifyDirective } from "../notebook/endpoint";
import { ConnectionModel } from "./configModel";

// ---- connections --------------------------------------------------------------------------

export function connectionLabel(connection: ConnectionModel): string {
    return connection.name;
}

/**
 * URL plus "· basic auth" / "· default" markers. Plain words, not `$(...)` codicons —
 * `TreeItem.description` is rendered as literal text, unlike QuickPick labels.
 */
export function connectionDescription(connection: ConnectionModel): string {
    const parts = [connection.url];
    if (connection.authType === "basic") {
        parts.push("· basic auth");
    }
    if (connection.schema === "workspace") {
        parts.push("· workspace schema");
    }
    if (connection.default) {
        parts.push("· default");
    }
    return parts.join(" ");
}

export function connectionIcon(connection: ConnectionModel): string {
    return connection.default ? "star-full" : "plug";
}

/**
 * Space-separated facets for the item's `contextValue`, matched by `viewItem =~ /.../ `
 * `when` clauses in `package.json` (e.g. gating the credentials action to basic auth).
 */
export function connectionContextValue(connection: ConnectionModel): string {
    const parts = ["connection"];
    if (connection.authType === "basic") {
        parts.push("basic");
    }
    if (connection.default) {
        parts.push("default");
    }
    return parts.join(" ");
}

/**
 * A connection name must be non-empty, contain no whitespace (names are written into
 * `# [endpoint=...]` directives, whose value ends at the first whitespace), classify as
 * a *name* under `classifyDirective` in `endpoint.ts` (no `.`/`/`/`\`, not a URL — the
 * single source of truth for how a directive is read), and be unique among the other
 * connections. `currentName` excludes the connection being edited from the uniqueness
 * check.
 */
export function validateConnectionName(
    name: string,
    existingNames: string[],
    currentName?: string,
): string | undefined {
    const trimmed = name.trim();
    if (trimmed === "") {
        return "Enter a connection name.";
    }
    if (/\s/.test(trimmed)) {
        return "Connection names can't contain whitespace (they're used in # [endpoint=…] directives).";
    }
    if (classifyDirective(trimmed) !== "name") {
        return "Connection names can't contain '.', '/', or '\\' (that would look like a file path).";
    }
    if (existingNames.some((existing) => existing !== currentName && existing === trimmed)) {
        return `"${trimmed}" is already used by another connection.`;
    }
    return undefined;
}

const HTTP_URL = /^https?:\/\/\S+$/i;

export function validateRequiredUrl(url: string): string | undefined {
    return HTTP_URL.test(url.trim()) ? undefined : "Enter an http(s):// URL.";
}

/** Empty is allowed (the field is optional and gets derived); anything else must be a URL. */
export function validateOptionalUrl(url: string): string | undefined {
    const trimmed = url.trim();
    if (trimmed === "") {
        return undefined;
    }
    return HTTP_URL.test(trimmed) ? undefined : "Enter an http(s):// URL, or leave empty.";
}

// ---- validation section --------------------------------------------------------------------

export interface LevelOption {
    value: string;
    detail: string;
}

/** The `cimvocabcheck.strictness` levels, in the schema's declared order. */
export const STRICTNESS_LEVELS: LevelOption[] = [
    {
        value: "permissive",
        detail: "Only unknown-term and syntax errors; semantic checks and hints are suppressed.",
    },
    { value: "default", detail: "All checks, original severities. Only errors fail validation." },
    { value: "strict", detail: "All checks; warnings are promoted to errors." },
    { value: "pedantic", detail: "All checks; warnings and hints are promoted to errors." },
];

/** The `cimvocabcheck.standardVocabulary` modes. */
export const STANDARD_VOCABULARY_OPTIONS: LevelOption[] = [
    { value: "check", detail: "Typos in rdf/rdfs/owl/sh terms are reported as errors." },
    { value: "ignore", detail: "Terms in these namespaces are accepted without inspection." },
];

/** Effective strictness: the config's own default value doubles as the "unset" display. */
export function strictnessDescription(value: string | undefined): string {
    const trimmed = value?.trim();
    return trimmed ? trimmed : "default";
}

/** The effective mode ("check" when unset), without the "(default)" annotation. */
export function effectiveStandardVocabulary(value: string | undefined): string {
    const trimmed = value?.trim();
    return trimmed ? trimmed : "check";
}

export function standardVocabularyDescription(value: string | undefined): string {
    const effective = effectiveStandardVocabulary(value);
    return value?.trim() ? effective : `${effective} (default)`;
}

/**
 * There is no bundled default schema and no implicit directory: with the directory unset,
 * validation runs on the listed schema files alone — or syntax-only when there are none.
 */
export function schemasDirectoryDescription(
    value: string | undefined,
    schemaFileCount: number,
): string {
    const trimmed = value?.trim();
    if (trimmed) {
        return trimmed;
    }
    return schemaFileCount > 0
        ? "not set (schema files below are used)"
        : "not set (validation is syntax-only)";
}

/** Selecting the schema's own default value clears the field, keeping the file minimal. */
export function strictnessValueToWrite(picked: string): string | undefined {
    return picked === "default" ? undefined : picked;
}

export function standardVocabularyValueToWrite(picked: string): string | undefined {
    return picked === "check" ? undefined : picked;
}

// ---- query templates -----------------------------------------------------------------------

/** Without a root, `{{include:…}}` paths resolve against the config file's folder. */
export function templatesRootDescription(value: string | undefined): string {
    const trimmed = value?.trim();
    return trimmed ? trimmed : "not set (config folder)";
}

/**
 * A graph placeholder name is what goes between `{{graph:` and `}}`: non-empty, no whitespace,
 * no braces or `|` (they would end the directive), and unique. `currentName` excludes the entry
 * being edited from the uniqueness check.
 */
export function validateGraphPlaceholderName(
    name: string,
    existingNames: string[],
    currentName?: string,
): string | undefined {
    const trimmed = name.trim();
    if (trimmed === "") {
        return "Enter a placeholder name.";
    }
    if (/[\s{}|]/.test(trimmed)) {
        return "Placeholder names can't contain whitespace, '{', '}' or '|'.";
    }
    if (existingNames.some((existing) => existing !== currentName && existing === trimmed)) {
        return `"${trimmed}" is already mapped.`;
    }
    return undefined;
}

const ABSOLUTE_IRI = /^[A-Za-z][A-Za-z0-9+.-]*:[^\s<>"{}|^`\\]+$/;
const SPARQL_VARIABLE = /^[?$][\p{L}\p{N}_]+$/u;

/**
 * The graph a placeholder stands for: an absolute IRI (bare or in `<…>`), or a SPARQL variable
 * such as `?g`.
 */
export function validateGraphTarget(value: string): string | undefined {
    const trimmed = value.trim();
    const iri = trimmed.startsWith("<") && trimmed.endsWith(">") ? trimmed.slice(1, -1) : trimmed;
    if (ABSOLUTE_IRI.test(iri) || SPARQL_VARIABLE.test(trimmed)) {
        return undefined;
    }
    return "Enter an absolute IRI, e.g. http://example.org/graphs/EQ, or a variable such as ?g.";
}

// ---- execution section ---------------------------------------------------------------------

export function numberSettingDescription(value: number | undefined, defaultValue: number): string {
    return value !== undefined ? String(value) : `${defaultValue} (default)`;
}

/** `showInputBox` validator for the integer notebook settings (empty clears the field). */
export function validatePositiveIntegerOrEmpty(input: string): string | undefined {
    if (input.trim() === "") {
        return undefined;
    }
    return /^\d+$/.test(input.trim()) && Number(input.trim()) > 0
        ? undefined
        : "Enter a positive whole number, or leave empty to reset to the default.";
}
