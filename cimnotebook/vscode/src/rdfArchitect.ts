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
 * The parts of the RDFArchitect integration that are decided by strings alone: the links the
 * extension builds, the names it agrees on with RDFArchitect and with the language server, and the
 * term links the language server answers go-to-definition with.
 *
 * Kept free of `vscode` imports so it can be unit-tested in plain Node.
 */

import * as path from "path";

/**
 * The URI scheme of the language server's go-to-definition links into RDFArchitect:
 * `rdfarchitect://term/<payload>/<profile>/<name>`. Nothing backs them on disk.
 */
export const RDFA_TERM_SCHEME = "rdfarchitect";

/**
 * One spelling for one instance, so two base URLs can be compared.
 *
 * A base URL reaches the extension from three places that disagree about the trailing slash: the
 * `cimnotebook.rdfArchitectUrl` setting as typed, `new URL(...).toString()` (which *adds* one to a
 * bare origin), and the language server, whose `RdfArchitectSource` strips them. The session the
 * embedded view reports is paired with one of those spellings and then compared against another —
 * so without this, a connected session can go unrecognised and a schema meant for it is handed
 * over as a read-only snapshot instead. Stripping trailing slashes matches what the server does.
 *
 * @throws TypeError if the value is not a URL
 */
export function normalizeBaseUrl(url: string): string {
    return new URL(url.trim()).toString().replace(/\/+$/, "");
}

/** The origin of a URL, or undefined when it is not one. */
export function originOf(url: string): string | undefined {
    try {
        return new URL(url).origin;
    } catch {
        return undefined;
    }
}

const HTML_ESCAPES: Record<string, string> = {
    "&": "&amp;",
    "<": "&lt;",
    ">": "&gt;",
    '"': "&quot;",
    "'": "&#39;",
};

/**
 * Escapes text for an HTML attribute value or element content. A URL needs it too: `new URL`
 * keeps a `"` in the host, and the instance URL comes from a setting a repository can set.
 */
export function escapeHtml(text: string): string {
    return text.replace(/[&<>"']/g, (c) => HTML_ESCAPES[c] ?? c);
}

/** Where in RDFArchitect a term should open: every part narrows the lookup, and all are optional. */
export interface TermLocation {
    workspace?: string;
    schema?: string;
    /** A snapshot to load first, for a term whose schema was read from one. */
    snapshot?: string;
}

/**
 * RDFArchitect's deep link for a term. Every kind of term uses the `class` parameter: a class opens
 * itself, an attribute, association or enum entry opens the class declaring it.
 *
 * `workspace` and `schema` narrow the lookup — a term is routinely declared in several profiles,
 * and without them RDFArchitect opens whichever schema of whichever workspace it finds it in first.
 * With a `snapshot`, the link is a snapshot link (`/?snapshot=`), which RDFArchitect 2.0 loads into
 * the session before opening the same parameters: the snapshot was read by the language server in
 * a session of its own, and the panel's may never have loaded it.
 */
export function termDeepLink(base: string, iri: string, location: TermLocation = {}): string {
    const url = new URL(base);
    const root = url.pathname.replace(/\/+$/, "");
    url.pathname = location.snapshot ? `${root}/` : `${root}/mainpage`;
    if (location.snapshot) {
        url.searchParams.set("snapshot", location.snapshot);
    }
    if (location.workspace) {
        url.searchParams.set("workspace", location.workspace);
    }
    if (location.schema) {
        url.searchParams.set("schema", location.schema);
    }
    url.searchParams.set("class", iri);
    return url.toString();
}

/**
 * Workspace name for an imported schema: the config file's directory name, sanitised.
 *
 * A relative path has no directory to name it after — `path.dirname` answers "." — and a workspace
 * called "." is not a name anybody asked for. The IntelliJ plugin resolves the same case to the
 * fallback, and the two should not disagree about what a workspace is called.
 */
export function workspaceNameFor(configFile: string): string {
    const dir = path.basename(path.dirname(configFile));
    if (dir === "" || dir === "." || dir === "..") {
        return "cimnotebook";
    }
    return dir.replace(/[^A-Za-z0-9._-]/g, "_");
}

/**
 * The name RDFArchitect gives a snapshot once it is loaded, which is what the address bar shows and
 * what the language server parses back into a snapshot token — the two have to agree.
 */
export function snapshotWorkspaceName(workspace: string, token: string): string {
    return `SNAPSHOT_${workspace}_${token}`;
}

/**
 * The fields of a term link's path — `class`, and where known `base`, `workspace`, `schema` and
 * `snapshot` — or
 * undefined when it is not one. The payload is the language server's percent-encoded `key=value`
 * directive, Base64url-encoded so that decoding the URI cannot tear an encoded value apart; both
 * sides have to read it the same way.
 */
export function parseTermLink(linkPath: string): Map<string, string> | undefined {
    const payload = linkPath.split("/")[1];
    if (!payload || !/^[A-Za-z0-9_-]+$/.test(payload)) {
        return undefined;
    }
    const directive = Buffer.from(payload, "base64url").toString("utf8");
    const fields = new Map<string, string>();
    for (const pair of directive.trim().split(" ")) {
        const eq = pair.indexOf("=");
        if (eq > 0) {
            fields.set(pair.slice(0, eq), decodeURIComponent(pair.slice(eq + 1)));
        }
    }
    return fields.has("class") ? fields : undefined;
}

/**
 * The workspace names in a `GET /api/workspaces` response, which lists each workspace as a
 * `{name, readOnly, prefixes}` object.
 */
export function workspaceNames(listing: unknown): string[] {
    if (!Array.isArray(listing)) {
        return [];
    }
    return listing
        .map((entry: unknown) =>
            typeof entry === "object" && entry !== null && "name" in entry
                ? String((entry as { name: unknown }).name)
                : "",
        )
        .filter((name) => name !== "");
}

/** The part of an IRI after its last `#` or `/`. */
export function localNameOf(iri: string): string {
    return iri.split(/[#/]/).pop() || iri;
}

/** A namespace binding of an RDFArchitect import's prefix comparison. */
interface PrefixBinding {
    iri: string;
    fileNames: string[];
}

/** What one file of an import could not carry over: a resource, and why. */
interface UncarriedItem {
    resource: string;
    reason?: string | null;
}

/**
 * RDFArchitect's import job status (`GET /api/workspaces/<ws>/imports/<jobId>`), as far as it is
 * read. What a finished import of schema files wrote is under `outcome`.
 */
export interface ImportJobStatus {
    state:
        | "RUNNING"
        | "SCANNING_PREFIXES"
        | "AWAITING_PREFIX_RESOLUTION"
        | "COMPLETED"
        | "CANCELLED"
        | "FAILED";
    files?: {
        fileName: string;
        state: "PENDING" | "RUNNING" | "IMPORTED" | "SCANNED" | "FAILED" | "SKIPPED";
    }[];
    outcome?: {
        kind?: string;
        schemaNames?: string[];
        failedFileNames?: string[];
        warnings?: { fileName: string; schemaName?: string | null; items?: UncarriedItem[] }[];
    } | null;
    prefixComparison?: {
        prefix: string;
        workspace: PrefixBinding | null;
        imported: PrefixBinding[];
        contested: boolean;
    }[];
    errorMessage?: string | null;
}

/**
 * What a running import is doing, for a progress display: a line to show, and how far through its
 * files it is (0–1) once the files are known.
 */
export function importProgress(status: ImportJobStatus): { message: string; fraction?: number } {
    if (status.state === "SCANNING_PREFIXES") {
        return { message: "Checking namespace prefixes…", fraction: 0 };
    }
    if (status.state === "AWAITING_PREFIX_RESOLUTION") {
        return { message: "Resolving namespace prefix conflicts…", fraction: 0 };
    }
    const files = status.files ?? [];
    if (files.length === 0) {
        return { message: "Preparing the import…" };
    }
    const done = files.filter((f) => f.state !== "PENDING" && f.state !== "RUNNING").length;
    const fraction = done / files.length;
    const current =
        files.find((f) => f.state === "RUNNING") ?? files.find((f) => f.state === "PENDING");
    return current
        ? { message: `Importing ${done + 1} of ${files.length}: ${current.fileName}`, fraction }
        : { message: `Imported ${done} of ${files.length} files`, fraction };
}

/**
 * What answering an import's prefix conflicts with no decisions does, one line per contested prefix:
 * the prefix stays with the workspace's namespace, or else with the first file declaring it, and
 * every other namespace claiming it is imported without a prefix.
 */
export function defaultPrefixDecisions(status: ImportJobStatus): string[] {
    return (status.prefixComparison ?? [])
        .filter((c) => c.contested)
        .map((c) => {
            const holder = c.workspace?.iri ?? c.imported[0]?.iri;
            const others = c.imported
                .filter((b) => b.iri !== holder)
                .map((b) => `<${b.iri}> (${b.fileNames.join(", ")})`);
            return `${c.prefix} stays bound to <${holder}>; imported without a prefix: ${others.join(", ")}`;
        });
}

/** Whether an import job has ended, and so stored whatever it is going to store. */
export function isSettled(status: ImportJobStatus): boolean {
    return ["COMPLETED", "FAILED", "CANCELLED"].includes(status.state);
}

/** The files a finished import could not parse. */
export function failedFiles(status: ImportJobStatus): string[] {
    return status.outcome?.failedFileNames ?? [];
}

/**
 * What a finished import stored but could not carry over as the file had it, one line per file:
 * each resource, and why where RDFArchitect says so.
 */
export function uncarriedItems(status: ImportJobStatus): string[] {
    return (status.outcome?.warnings ?? [])
        .filter((w) => (w.items ?? []).length > 0)
        .map(
            (w) =>
                `${w.fileName}: ${(w.items ?? [])
                    .map((i) => (i.reason ? `${i.resource} (${i.reason})` : i.resource))
                    .join(", ")}`,
        );
}

/** Thrown when an import into the connected session ended early but left its workspace there. */
export class PartialImportError extends Error {
    constructor(
        readonly workspace: string,
        cause: unknown,
    ) {
        const reason = cause instanceof Error ? cause.message : String(cause);
        super(
            `${reason.replace(/[.\s]+$/, "")}. The schemas imported so far stay in workspace ` +
                `"${workspace}": delete it in RDFArchitect before sending the schema again.`,
            { cause },
        );
    }
}

/**
 * Runs an import that creates {@code workspace} in the connected session.
 *
 * RDFArchitect stores the files it could read even when others failed or the import was cancelled,
 * and the next send is refused as long as that workspace is there. It creates none when it stored
 * nothing, so it is asked rather than assumed. However the import ended, the language server reads
 * that session and has to look again.
 *
 * @throws PartialImportError when the import failed or was cancelled and left the workspace behind
 */
export async function importIntoSession<T>(
    workspace: string,
    steps: {
        run: () => Promise<T>;
        listWorkspaces: () => Promise<string[]>;
        refresh: () => Promise<void>;
    },
): Promise<T> {
    try {
        return await steps.run();
    } catch (err) {
        const held = await steps.listWorkspaces().catch((): string[] => []);
        throw held.includes(workspace) ? new PartialImportError(workspace, err) : err;
    } finally {
        await steps.refresh();
    }
}

/**
 * What an instance's answer to `GET /api/session`, sent with a remembered session id, says about
 * that session.
 *
 * RDFArchitect answers with the id of the session the request belongs to, and gives a request whose
 * session it does not know a new one — so a different id means the remembered session is gone.
 * Anything else (an error status, an answer without an id, no answer at all) says nothing about
 * it: an instance that is briefly down must not cost the user a session that is still there.
 */
export function sessionVerdict(
    status: number | undefined,
    body: unknown,
    id: string,
): "alive" | "gone" | "unknown" {
    if (status === undefined || status < 200 || status >= 300) {
        return "unknown";
    }
    const answered =
        typeof body === "object" && body !== null && "id" in body
            ? (body as { id: unknown }).id
            : undefined;
    if (typeof answered !== "string" || answered === "") {
        return "unknown";
    }
    return answered === id ? "alive" : "gone";
}

/** The slice of a VS Code `CancellationToken` a request needs, so this file stays vscode-free. */
export interface Cancellation {
    readonly isCancellationRequested: boolean;
    onCancellationRequested(listener: () => void): { dispose(): void };
}

/**
 * The signal one request to RDFArchitect runs under: aborted after {@code timeoutMs}, or as soon as
 * {@code cancellation} is requested. Covers reading the body too, which a deadline checked between
 * requests cannot: a connection that stalls mid-response would otherwise hold its caller for good.
 */
export function requestSignal(timeoutMs: number, cancellation?: Cancellation): AbortSignal {
    const timeout = AbortSignal.timeout(timeoutMs);
    if (!cancellation) {
        return timeout;
    }
    const cancelled = new AbortController();
    if (cancellation.isCancellationRequested) {
        cancelled.abort();
    } else {
        const subscription = cancellation.onCancellationRequested(() => {
            subscription.dispose();
            cancelled.abort();
        });
    }
    return AbortSignal.any([timeout, cancelled.signal]);
}

/**
 * Waits while {@code pending} says so, but no longer than {@code timeoutMs}, and not once
 * {@code cancellation} is requested.
 */
export async function waitWhile(
    pending: () => boolean,
    timeoutMs: number,
    cancellation?: Cancellation,
): Promise<void> {
    const deadline = Date.now() + timeoutMs;
    while (pending() && Date.now() < deadline && !cancellation?.isCancellationRequested) {
        await new Promise((resolve) => setTimeout(resolve, 100));
    }
}

/**
 * Replaces every occurrence of a secret in {@code text}. The language client's trace records the
 * complete parameters of every request, including the session id handed to the language server.
 */
export function redactSecrets(text: string, secrets: Iterable<string>): string {
    let redacted = text;
    for (const secret of secrets) {
        if (secret) {
            redacted = redacted.split(secret).join("[redacted]");
        }
    }
    return redacted;
}
