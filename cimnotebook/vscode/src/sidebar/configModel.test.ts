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

import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { applyConfigModel, ConfigModel, parseConfigModel } from "./configModel";

const CONFIG = `{
  // keep me: file header comment
  "cimvocabcheck": {
    // keep me: strictness comment
    "strictness": "default",
    "schemas": ["a.rdf", "b.rdf"]
  },
  "cimnotebook": {
    "queryTimeoutSeconds": 30,
    "connections": [
      { "name": "local", "url": "http://localhost:3030/ds/query", "default": true }
    ]
  }
}
`;

describe("parseConfigModel", () => {
    it("reads both sections leniently", () => {
        const model = parseConfigModel(CONFIG);
        assert.equal(model.strictness, "default");
        assert.deepEqual(model.schemas, ["a.rdf", "b.rdf"]);
        assert.equal(model.queryTimeoutSeconds, 30);
        assert.equal(model.maxRows, undefined);
        assert.deepEqual(model.connections, [
            {
                name: "local",
                url: "http://localhost:3030/ds/query",
                updateUrl: undefined,
                shaclUrl: undefined,
                authType: undefined,
                default: true,
                schema: undefined,
                rawIndex: 0,
            },
        ]);
    });

    it("tolerates comments, trailing commas, and garbage", () => {
        assert.deepEqual(parseConfigModel('{ /* c */ "cimvocabcheck": { }, }').schemas, undefined);
        assert.equal(parseConfigModel("not json").strictness, undefined);
        assert.equal(parseConfigModel("").strictness, undefined);
    });
});

describe("applyConfigModel", () => {
    it("changes only the edited value and keeps comments elsewhere", () => {
        const model = parseConfigModel(CONFIG);
        model.strictness = "strict";

        const result = applyConfigModel(CONFIG, model);

        assert.ok(result.includes('"strictness": "strict"'));
        assert.ok(result.includes("keep me: file header comment"));
        assert.ok(result.includes("keep me: strictness comment"));
        assert.ok(
            result.includes('"schemas": ["a.rdf", "b.rdf"]'),
            "untouched array kept verbatim",
        );
        assert.deepEqual(parseConfigModel(result).connections, model.connections);
    });

    it("is a no-op for an unchanged model", () => {
        assert.equal(applyConfigModel(CONFIG, parseConfigModel(CONFIG)), CONFIG);
    });

    it("removes a property when the form clears it", () => {
        const model = parseConfigModel(CONFIG);
        model.strictness = "";

        const result = applyConfigModel(CONFIG, model);

        assert.ok(!result.includes('"strictness"'));
        assert.ok(result.includes("keep me: file header comment"));
    });

    it("replaces the connections array and drops empty optional fields", () => {
        const model = parseConfigModel(CONFIG);
        model.connections = [
            {
                name: "prod",
                url: "https://example.org/query",
                updateUrl: "  ",
                authType: "basic",
                default: false,
            },
        ];

        const parsedBack = parseConfigModel(applyConfigModel(CONFIG, model));

        assert.deepEqual(parsedBack.connections, [
            {
                name: "prod",
                url: "https://example.org/query",
                updateUrl: undefined,
                shaclUrl: undefined,
                authType: "basic",
                default: undefined,
                schema: undefined,
                rawIndex: 0,
            },
        ]);
    });

    it("writes, reads back, and clears a connection's workspace schema source", () => {
        const model = parseConfigModel(CONFIG);
        model.connections = [{ ...model.connections![0], schema: "workspace" }];

        const withSchema = applyConfigModel(CONFIG, model);

        assert.ok(withSchema.includes('"schema": "workspace"'));
        assert.equal(parseConfigModel(withSchema).connections![0].schema, "workspace");

        const cleared = parseConfigModel(withSchema);
        cleared.connections = [{ ...cleared.connections![0], schema: undefined }];
        assert.ok(!applyConfigModel(withSchema, cleared).includes('"schema"'));
    });

    it("reads an explicit endpoint schema source as the default", () => {
        const text = `{ "cimnotebook": { "connections": [
            { "name": "a", "url": "http://h/query", "schema": "endpoint" } ] } }`;
        assert.equal(parseConfigModel(text).connections![0].schema, undefined);
    });

    // A config the sidebar's form model cannot fully represent: comments between and inside
    // entries, a field the form does not know, and a work-in-progress entry without a url.
    const HANDWRITTEN = `{
  "cimnotebook": {
    "connections": [
      // production — ask ops for credentials
      {
        "name": "prod",
        "url": "https://example.org/query",
        "description": "the shared instance"
      },
      { "name": "wip" },
      { "name": "local", "url": "http://localhost:3030/ds/query" }
    ]
  }
}
`;

    it("edits one connection in place, keeping comments, unknown fields, and skipped entries", () => {
        const model = parseConfigModel(HANDWRITTEN);
        const local = model.connections?.find((c) => c.name === "local");
        assert.ok(local);
        local.default = true;

        const result = applyConfigModel(HANDWRITTEN, model);

        assert.ok(result.includes("production — ask ops for credentials"), "comment kept");
        assert.ok(result.includes('"description": "the shared instance"'), "unknown field kept");
        assert.ok(result.includes('{ "name": "wip" }'), "incomplete entry kept verbatim");
        const parsedBack = parseConfigModel(result);
        assert.equal(parsedBack.connections?.find((c) => c.name === "local")?.default, true);
        assert.equal(parsedBack.connections?.find((c) => c.name === "prod")?.default, undefined);
    });

    it("removes exactly the targeted entry by its raw-array position", () => {
        const model = parseConfigModel(HANDWRITTEN);
        model.connections = model.connections?.filter((c) => c.name !== "prod");

        const result = applyConfigModel(HANDWRITTEN, model);

        assert.ok(!result.includes('"prod"'));
        // The neighbor may get reformatted by the removal edit, but it must survive.
        assert.ok(result.includes('"wip"'), "skipped entry survives the removal");
        assert.ok(result.includes('"local"'));
    });

    it("appends a new connection without rewriting existing entries", () => {
        const model = parseConfigModel(HANDWRITTEN);
        model.connections = [
            ...(model.connections ?? []),
            { name: "new", url: "http://h/q", default: true },
        ];

        const result = applyConfigModel(HANDWRITTEN, model);

        assert.ok(result.includes("production — ask ops for credentials"), "comment kept");
        assert.ok(result.includes('{ "name": "wip" }'), "skipped entry kept");
        const parsedBack = parseConfigModel(result);
        assert.deepEqual(
            parsedBack.connections?.map((c) => c.name),
            ["prod", "local", "new"],
        );
        assert.equal(parsedBack.connections?.find((c) => c.name === "new")?.default, true);
    });

    const TEMPLATES = `{
  "cimvocabcheck": {
    "templates": {
      "root": "sparql",
      "graphs": {
        // keep me: graph comment
        "eq": "http://example.org/graphs/EQ",
        "tp": "http://example.org/graphs/TP"
      }
    }
  }
}
`;

    it("reads the templates root and graph placeholders", () => {
        const model = parseConfigModel(TEMPLATES);
        assert.equal(model.templatesRoot, "sparql");
        assert.deepEqual(model.templateGraphs, {
            eq: "http://example.org/graphs/EQ",
            tp: "http://example.org/graphs/TP",
        });
        assert.equal(parseConfigModel(CONFIG).templateGraphs, undefined);
        assert.equal(applyConfigModel(TEMPLATES, model), TEMPLATES, "unchanged model is a no-op");
    });

    it("creates the templates block when a root or placeholder is first set", () => {
        const model = parseConfigModel(CONFIG);
        model.templatesRoot = " . ";
        model.templateGraphs = { example: "http://example.org/graphs/EQ" };

        const result = applyConfigModel(CONFIG, model);

        assert.ok(result.includes("keep me: strictness comment"));
        const parsedBack = parseConfigModel(result);
        assert.equal(parsedBack.templatesRoot, ".");
        assert.deepEqual(parsedBack.templateGraphs, { example: "http://example.org/graphs/EQ" });
    });

    it("edits, renames and removes placeholders key by key, keeping comments", () => {
        const model = parseConfigModel(TEMPLATES);
        model.templateGraphs = {
            eq: "http://example.org/graphs/EQ2",
            topology: "http://example.org/graphs/TP",
        };

        const result = applyConfigModel(TEMPLATES, model);

        assert.ok(result.includes("keep me: graph comment"));
        assert.deepEqual(parseConfigModel(result).templateGraphs, {
            eq: "http://example.org/graphs/EQ2",
            topology: "http://example.org/graphs/TP",
        });
    });

    it("leaves graph placeholders as written when something else is edited", () => {
        const text =
            '{ "cimvocabcheck": { "templates": { "graphs": { "todo": "", " tp ": "urn:tp" } } } }';
        const model = parseConfigModel(text);
        model.maxRows = 5;
        const result = applyConfigModel(text, model);
        assert.deepEqual(parseConfigModel(result).templateGraphs, { todo: "", " tp ": "urn:tp" });
    });

    it("drops the graphs object with its last placeholder but keeps the templates block", () => {
        const model = parseConfigModel(TEMPLATES);
        model.templateGraphs = {};
        model.templatesRoot = undefined;

        const result = applyConfigModel(TEMPLATES, model);

        assert.ok(!result.includes('"graphs"'));
        assert.ok(!result.includes('"root"'));
        assert.ok(result.includes('"templates"'), "the block still switches templates on");
    });

    it("builds a full config from empty text", () => {
        const model: ConfigModel = {
            strictness: "strict",
            queryTimeoutSeconds: 10,
            connections: [{ name: "local", url: "http://h/q", default: true }],
        };

        const result = applyConfigModel("", model);
        const parsedBack = parseConfigModel(result);

        assert.equal(parsedBack.strictness, "strict");
        assert.equal(parsedBack.queryTimeoutSeconds, 10);
        assert.equal(parsedBack.connections?.[0].name, "local");
        assert.equal(parsedBack.connections?.[0].default, true);
    });
});
