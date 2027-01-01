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

import { strict as assert } from "node:assert";
import { describe, it } from "node:test";
import {
    type Cancellation,
    defaultPrefixDecisions,
    escapeHtml,
    failedFiles,
    importIntoSession,
    importProgress,
    type ImportJobStatus,
    localNameOf,
    normalizeBaseUrl,
    originOf,
    parseTermLink,
    PartialImportError,
    redactSecrets,
    requestSignal,
    sessionVerdict,
    snapshotWorkspaceName,
    termDeepLink,
    uncarriedItems,
    waitWhile,
    workspaceNameFor,
    workspaceNames,
} from "../rdfArchitect";

describe("normalizeBaseUrl", () => {
    it("gives one spelling to the forms a base URL arrives in", () => {
        // The setting as typed, new URL().toString() (which adds the slash), and the language
        // server's own form (which strips it) must all compare equal.
        const spellings = [
            "http://localhost:3000",
            "http://localhost:3000/",
            "http://localhost:3000//",
            new URL("http://localhost:3000").toString(),
            "  http://localhost:3000/  ",
        ];
        for (const spelling of spellings) {
            assert.equal(normalizeBaseUrl(spelling), "http://localhost:3000");
        }
    });

    it("keeps a deployment path, without its trailing slash", () => {
        assert.equal(normalizeBaseUrl("https://host/rdfa/"), "https://host/rdfa");
    });

    it("rejects something that is not a URL", () => {
        assert.throws(() => normalizeBaseUrl("not a url"));
    });
});

describe("originOf", () => {
    it("gives the origin a page reports as event.origin", () => {
        assert.equal(
            originOf("http://localhost:3000/rdfa/mainpage?class=x"),
            "http://localhost:3000",
        );
        assert.equal(originOf("https://HOST:443/"), "https://host");
    });

    it("answers undefined for something that is not a URL", () => {
        assert.equal(originOf("not a url"), undefined);
    });
});

describe("escapeHtml", () => {
    it("keeps a quote in a URL's host from ending the attribute it is written into", () => {
        // new URL accepts a quote in the host, and the instance URL is a setting a repository sets.
        const url = new URL('http://x"srcdoc="y').toString();
        assert.ok(url.includes('"'));
        assert.ok(!escapeHtml(url).includes('"'));
    });

    it("escapes every character that is special in markup", () => {
        assert.equal(escapeHtml(`a&b<c>d"e'f`), "a&amp;b&lt;c&gt;d&quot;e&#39;f");
    });
});

describe("termDeepLink", () => {
    it("addresses a term through the class parameter", () => {
        assert.equal(
            termDeepLink("http://localhost:3000", "http://iec.ch/TC57/CIM100#ACLineSegment"),
            "http://localhost:3000/mainpage?class=http%3A%2F%2Fiec.ch%2FTC57%2FCIM100%23ACLineSegment",
        );
    });

    it("pins the profile with the workspace and schema when they are known", () => {
        const url = new URL(
            termDeepLink("http://localhost:3000/", "urn:x#T", {
                workspace: "cgmes-3.0",
                schema: "EQ profile",
            }),
        );
        assert.equal(url.pathname, "/mainpage");
        assert.equal(url.searchParams.get("workspace"), "cgmes-3.0");
        // The schema is named after a file, so it can carry spaces — they must survive the trip.
        assert.equal(url.searchParams.get("schema"), "EQ profile");
    });

    it("leaves out what is not known, rather than sending it empty", () => {
        const url = new URL(termDeepLink("http://host:3000", "urn:x#T", { schema: "" }));
        assert.equal(url.searchParams.has("workspace"), false);
        assert.equal(url.searchParams.has("schema"), false);
        assert.equal(url.searchParams.has("snapshot"), false);
    });

    it("loads a snapshot first, through a snapshot link that forwards the rest", () => {
        // RDFArchitect 2.0 loads /?snapshot= into the session, then opens the parameters it carries;
        // the language server read the snapshot in a session of its own, not the panel's.
        const url = new URL(
            termDeepLink("http://host:3000/rdfa", "urn:x#T", { snapshot: "tok", schema: "EQ" }),
        );
        assert.equal(url.pathname, "/rdfa/");
        assert.equal(url.searchParams.get("snapshot"), "tok");
        assert.equal(url.searchParams.get("schema"), "EQ");
        assert.equal(url.searchParams.get("class"), "urn:x#T");
    });

    it("keeps an instance served under a sub-path", () => {
        assert.match(
            termDeepLink("https://tools.corp/rdfa/", "urn:x#T"),
            /^https:\/\/tools\.corp\/rdfa\/mainpage\?/,
        );
    });
});

describe("workspaceNameFor", () => {
    it("names the workspace after the config file's directory", () => {
        assert.equal(workspaceNameFor("/home/u/projects/grid-model/opencgmes.jsonc"), "grid-model");
    });

    it("replaces what RDFArchitect would not accept in a name", () => {
        assert.equal(workspaceNameFor("/home/u/my grid (2026)/opencgmes.jsonc"), "my_grid__2026_");
    });

    it("falls back when there is no directory to name it after", () => {
        assert.equal(workspaceNameFor("opencgmes.jsonc"), "cimnotebook");
        assert.equal(workspaceNameFor("./opencgmes.jsonc"), "cimnotebook");
        assert.equal(workspaceNameFor("../opencgmes.jsonc"), "cimnotebook");
    });
});

describe("snapshotWorkspaceName", () => {
    it("builds the name RDFArchitect gives a loaded snapshot", () => {
        assert.equal(
            snapshotWorkspaceName("grid-model", "ffPKWuq2hw8WKBRn5VwEOA"),
            "SNAPSHOT_grid-model_ffPKWuq2hw8WKBRn5VwEOA",
        );
    });

    it("keeps the token last, which is how the language server recovers it", () => {
        // The workspace name may contain underscores, so only the trailing token is addressable —
        // see RdfArchitectSource.snapshotTokenOf, which reads it by length from the end.
        const name = snapshotWorkspaceName("my_grid_model", "iLdGrIScuO2wWUtWvNDvwQ");
        assert.equal(name.slice(-22), "iLdGrIScuO2wWUtWvNDvwQ");
        assert.equal(name.charAt(name.length - 23), "_");
    });
});

describe("parseTermLink", () => {
    /** A link path as the language server builds it: payload, profile, local name. */
    const linkPath = (directive: string) =>
        `/${Buffer.from(directive, "utf8").toString("base64url")}/CoreEquipment-EU/T`;

    it("reads the fields the language server encodes", () => {
        const fields = parseTermLink(
            linkPath(
                "class=urn%3Ax%23T base=http%3A%2F%2Fhost%3A3000 workspace=cgmes-3.0 schema=EQ%20profile snapshot=tok",
            ),
        );
        assert.equal(fields?.get("class"), "urn:x#T");
        assert.equal(fields?.get("base"), "http://host:3000");
        assert.equal(fields?.get("workspace"), "cgmes-3.0");
        // Percent-encoded because a schema is named after the file it was imported from.
        assert.equal(fields?.get("schema"), "EQ profile");
        assert.equal(fields?.get("snapshot"), "tok");
    });

    it("accepts a link that names only the term", () => {
        const fields = parseTermLink(linkPath("class=urn%3Ax%23T"));
        assert.equal(fields?.get("class"), "urn:x#T");
        assert.equal(fields?.has("base"), false);
    });

    it("rejects anything that does not name a term", () => {
        assert.equal(parseTermLink(linkPath("base=http%3A%2F%2Fhost")), undefined);
        assert.equal(parseTermLink("/not base64!/EQ/T"), undefined);
        assert.equal(parseTermLink(""), undefined);
    });
});

describe("localNameOf", () => {
    it("takes the part after the last separator", () => {
        assert.equal(localNameOf("http://iec.ch/TC57/CIM100#ACLineSegment"), "ACLineSegment");
        assert.equal(localNameOf("http://example.org/terms/Breaker"), "Breaker");
    });

    it("returns the value itself when there is no separator", () => {
        assert.equal(localNameOf("ACLineSegment"), "ACLineSegment");
    });
});

describe("workspaceNames", () => {
    it("reads the names of workspace objects", () => {
        const listing = [
            { name: "cgmes-3.0", readOnly: false, prefixes: [] },
            { name: "draft", readOnly: true, prefixes: [] },
        ];
        assert.deepEqual(workspaceNames(listing), ["cgmes-3.0", "draft"]);
    });

    it("answers no names for anything but a list", () => {
        assert.deepEqual(workspaceNames({ error: "nope" }), []);
        assert.deepEqual(workspaceNames(null), []);
    });
});

describe("importProgress", () => {
    const running = (states: string[]): ImportJobStatus =>
        ({
            state: "RUNNING",
            files: states.map((state, i) => ({ fileName: `f${i}.rdf`, state })),
        }) as ImportJobStatus;

    it("has no fraction before the files are known", () => {
        assert.deepEqual(importProgress({ state: "RUNNING", files: [] }), {
            message: "Preparing the import…",
        });
    });

    it("names the file being imported and counts the finished ones", () => {
        assert.deepEqual(importProgress(running(["IMPORTED", "FAILED", "RUNNING", "PENDING"])), {
            message: "Importing 3 of 4: f2.rdf",
            fraction: 0.5,
        });
    });

    it("names the next file between two files", () => {
        assert.equal(
            importProgress(running(["IMPORTED", "PENDING"])).message,
            "Importing 2 of 2: f1.rdf",
        );
    });

    it("reports every file as done once none is left", () => {
        assert.deepEqual(importProgress(running(["IMPORTED", "SKIPPED"])), {
            message: "Imported 2 of 2 files",
            fraction: 1,
        });
    });

    it("says when it is waiting on namespace prefixes", () => {
        assert.equal(
            importProgress({ state: "AWAITING_PREFIX_RESOLUTION" }).message,
            "Resolving namespace prefix conflicts…",
        );
    });
});

describe("defaultPrefixDecisions", () => {
    const binding = (iri: string, ...fileNames: string[]) => ({ iri, fileNames });

    it("keeps a prefix with the workspace's namespace", () => {
        const status: ImportJobStatus = {
            state: "AWAITING_PREFIX_RESOLUTION",
            prefixComparison: [
                {
                    prefix: "ex:",
                    workspace: binding("http://w/#"),
                    imported: [binding("http://a/#", "a.ttl")],
                    contested: true,
                },
            ],
        };
        assert.deepEqual(defaultPrefixDecisions(status), [
            "ex: stays bound to <http://w/#>; imported without a prefix: <http://a/#> (a.ttl)",
        ]);
    });

    it("keeps a prefix new to the workspace with the first file, and skips uncontested ones", () => {
        const status: ImportJobStatus = {
            state: "AWAITING_PREFIX_RESOLUTION",
            prefixComparison: [
                {
                    prefix: "ex:",
                    workspace: null,
                    imported: [binding("http://a/#", "a.ttl"), binding("http://b/#", "b.ttl")],
                    contested: true,
                },
                {
                    prefix: "rdfs:",
                    workspace: null,
                    imported: [binding("http://rdfs/#", "a.ttl", "b.ttl")],
                    contested: false,
                },
            ],
        };
        assert.deepEqual(defaultPrefixDecisions(status), [
            "ex: stays bound to <http://a/#>; imported without a prefix: <http://b/#> (b.ttl)",
        ]);
    });
});

describe("import outcome", () => {
    const finished: ImportJobStatus = {
        state: "COMPLETED",
        outcome: {
            kind: "GraphsImported",
            schemaNames: ["EQ"],
            failedFileNames: ["broken.rdf"],
            warnings: [
                {
                    fileName: "EQ.rdf",
                    schemaName: "EQ",
                    items: [
                        { resource: "cims:foo", reason: "no domain" },
                        { resource: "cims:bar", reason: null },
                    ],
                },
                { fileName: "SSH.rdf", schemaName: "SSH", items: [] },
            ],
        },
    };

    it("names the files the import could not parse", () => {
        assert.deepEqual(failedFiles(finished), ["broken.rdf"]);
        assert.deepEqual(failedFiles({ state: "RUNNING" }), []);
    });

    it("lists what was not carried over, one line per file, with the reason where given", () => {
        assert.deepEqual(uncarriedItems(finished), ["EQ.rdf: cims:foo (no domain), cims:bar"]);
    });
});

describe("importIntoSession", () => {
    /** Runs an import that ends as {@code run} does, in a session then holding {@code held}. */
    const importWith = async (run: () => Promise<string[]>, held: () => Promise<string[]>) => {
        let refreshed = 0;
        const result = await importIntoSession("grid", {
            run,
            listWorkspaces: held,
            refresh: async () => void refreshed++,
        }).then(
            (notes) => ({ notes, error: undefined }),
            (error: unknown) => ({ notes: undefined, error }),
        );
        return { ...result, refreshed };
    };
    const failure = new Error("RDFArchitect could not parse: broken.rdf");
    const fails = () => Promise.reject(failure);

    it("says to delete the workspace when a failed import left one", async () => {
        const { error, refreshed } = await importWith(fails, async () => ["other", "grid"]);
        assert.ok(error instanceof PartialImportError);
        assert.equal(error.workspace, "grid");
        assert.equal(error.cause, failure);
        assert.equal(
            error.message,
            "RDFArchitect could not parse: broken.rdf. The schemas imported so far stay in " +
                'workspace "grid": delete it in RDFArchitect before sending the schema again.',
        );
        assert.equal(refreshed, 1);
    });

    it("says nothing about a workspace when the import stored nothing", async () => {
        const { error, refreshed } = await importWith(fails, async () => ["other"]);
        assert.equal(error, failure);
        assert.equal(refreshed, 1);
    });

    it("reports the import's own error when the session cannot be asked", async () => {
        const { error, refreshed } = await importWith(fails, () => Promise.reject(new Error("x")));
        assert.equal(error, failure);
        assert.equal(refreshed, 1);
    });

    it("has the language server look again after a complete import too", async () => {
        const { notes, refreshed } = await importWith(
            async () => ["a note"],
            async () => ["grid"],
        );
        assert.deepEqual(notes, ["a note"]);
        assert.equal(refreshed, 1);
    });
});

describe("sessionVerdict", () => {
    it("keeps a session the instance answers with", () => {
        assert.equal(sessionVerdict(200, { id: "abc" }, "abc"), "alive");
    });

    it("drops one only when the instance answered with another", () => {
        // RDFArchitect gives a request whose session it does not know a new one.
        assert.equal(sessionVerdict(200, { id: "new" }, "abc"), "gone");
    });

    it("says nothing about a session when the instance could not be asked", () => {
        // An outage, a server error, a proxy page: none of them means the session is gone.
        assert.equal(sessionVerdict(undefined, undefined, "abc"), "unknown");
        assert.equal(sessionVerdict(503, undefined, "abc"), "unknown");
        assert.equal(sessionVerdict(200, "<html>", "abc"), "unknown");
        assert.equal(sessionVerdict(200, { id: "" }, "abc"), "unknown");
    });
});

/** A cancellation the test requests by hand, shaped like VS Code's token. */
function manualCancellation(): Cancellation & { cancel(): void } {
    let listener: (() => void) | undefined;
    return {
        isCancellationRequested: false,
        onCancellationRequested(l) {
            listener = l;
            return { dispose: () => (listener = undefined) };
        },
        cancel() {
            (this as { isCancellationRequested: boolean }).isCancellationRequested = true;
            listener?.();
        },
    };
}

describe("requestSignal", () => {
    it("aborts once the timeout passes", async () => {
        const signal = requestSignal(10);
        await new Promise((resolve) => setTimeout(resolve, 50));
        assert.equal(signal.aborted, true);
    });

    it("aborts when the cancellation is requested", () => {
        const token = manualCancellation();
        const signal = requestSignal(60_000, token);
        assert.equal(signal.aborted, false);
        token.cancel();
        assert.equal(signal.aborted, true);
    });

    it("is aborted from the start when the cancellation already was", () => {
        const token = manualCancellation();
        token.cancel();
        assert.equal(requestSignal(60_000, token).aborted, true);
    });
});

describe("waitWhile", () => {
    it("waits for an answer that is on its way", async () => {
        let session: string | undefined;
        setTimeout(() => (session = "abc"), 50);
        await waitWhile(() => session === undefined, 60_000);
        assert.equal(session, "abc");
    });

    it("gives up after the timeout", async () => {
        await waitWhile(() => true, 10);
    });

    it("ends when the cancellation is requested", async () => {
        const token = manualCancellation();
        setTimeout(() => token.cancel(), 50);
        await waitWhile(() => true, 60_000, token);
    });
});

describe("redactSecrets", () => {
    it("replaces every occurrence of every secret", () => {
        const traced =
            'Params: {"command":"cimvocabcheck.connectRdfArchitect","arguments":["http://h","S1"]} S1 S2';
        assert.equal(
            redactSecrets(traced, ["S1", "S2"]),
            'Params: {"command":"cimvocabcheck.connectRdfArchitect","arguments":["http://h","[redacted]"]} [redacted] [redacted]',
        );
    });

    it("leaves text alone when there is nothing to hide", () => {
        assert.equal(redactSecrets("plain", []), "plain");
        assert.equal(redactSecrets("plain", [""]), "plain");
    });
});
