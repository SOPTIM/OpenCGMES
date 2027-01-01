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
import * as fs from "node:fs";
import * as path from "node:path";
import { describe, it } from "node:test";

/** The parts of package.json and package-lock.json that say which VS Code is needed. */
interface Manifest {
    engines?: Record<string, string>;
    devDependencies: Record<string, string>;
    packages: Record<string, { dev?: boolean; engines?: Record<string, string> }>;
}

const read = (file: string) =>
    JSON.parse(fs.readFileSync(path.join(__dirname, "../..", file), "utf8")) as Manifest;

/** The lowest `major.minor` a `^x.y.z` or `~x.y.z` range accepts, as numbers to compare. */
function floorOf(range: string | undefined): [number, number] {
    const match = /^[\^~](\d+)\.(\d+)\.\d+$/.exec(range ?? "");
    assert.ok(match, `unexpected version range: ${range}`);
    return [Number(match[1]), Number(match[2])];
}

describe("engines.vscode", () => {
    const manifest = read("package.json");
    const [major, minor] = floorOf(manifest.engines?.vscode);

    it("allows no VS Code that a locked dependency refuses to run in", () => {
        // vscode-languageclient throws in its constructor there, so the extension would install
        // but the language server would never start.
        const needing = Object.entries(read("package-lock.json").packages).filter(
            ([name, pkg]) => name !== "" && !pkg.dev && pkg.engines?.vscode,
        );
        assert.ok(needing.some(([name]) => name === "node_modules/vscode-languageclient"));
        for (const [name, pkg] of needing) {
            const [neededMajor, neededMinor] = floorOf(pkg.engines?.vscode);
            assert.ok(
                major > neededMajor || (major === neededMajor && minor >= neededMinor),
                `${name} needs VS Code ${pkg.engines?.vscode}`,
            );
        }
    });

    it("is what the code is type-checked against", () => {
        assert.deepEqual(floorOf(manifest.devDependencies["@types/vscode"]), [major, minor]);
    });
});
