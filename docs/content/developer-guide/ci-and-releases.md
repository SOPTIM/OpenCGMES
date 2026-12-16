---
title: CI & Releases
sidebar_position: 5
---

# CI & Releases

OpenCGMES ships its four products on **four independent CI/release trains**. Each product has its own `-ci` workflow (build, test, lint, publish SNAPSHOTs) and its own `-release` workflow (signed artifacts, triggered by a tag), so a change to one product never forces a release of another. Beyond the eight product workflows, two more round out the repository's `.github/workflows/`: a reusable Docker-image publisher shared by the CIMVocabCheck and cimxml2jsonld trains, and the docs site's own deploy workflow. This page describes the trains, the versioning scripts that feed them, and the supply-chain gates. See [Building](/developer-guide/building) for the underlying build commands.

## The ten workflows at a glance

| Product | CI workflow | Release workflow | Release tag | Released artifacts |
| --- | --- | --- | --- | --- |
| **CIMXML** | `cimxml-ci.yml` | `cimxml-release.yml` | `cimxml-vX.Y.Z` | Maven Central + GitHub Packages JAR; GitHub Release |
| **CIMVocabCheck** | `cimvocabcheck-ci.yml` | `cimvocabcheck-release.yml` | `cimvocabcheck-vX.Y.Z` | `cimvocabcheck-core` to Maven Central + GitHub Packages; core/cli/lsp JARs on the GitHub Release; `cimvocabcheck-cli` image to GHCR; the Python, .NET and Rust bindings to PyPI, NuGet and crates.io |
| **cimxml2jsonld** | `cimxml-cli-ci.yml` | `cimxml-cli-release.yml` | `cimxml-cli-vX.Y.Z` | distribution ZIP + fat JAR on the GitHub Release; `cimxml-cli` image to GHCR |
| **CIMNotebook** | `cimnotebook-ci.yml` | `cimnotebook-release.yml` | `cimnotebook-vX.Y.Z` | VSIX + IntelliJ zip on the GitHub Release; extension to the Visual Studio Marketplace + Open VSX; plugin to JetBrains Marketplace |

Each CI workflow is scoped by path filters, so it only runs when files it owns change (CIMVocabCheck, cimxml2jsonld and CIMNotebook CI also trigger on `cimxml/**` and the shared scripts, because they build against CIMXML).

Two workflows sit outside the train table:

- **`docker-publish.yml`** — a reusable (`workflow_call`) workflow, not triggered directly, that builds a CLI image and pushes it to GHCR; its `component` input selects the schema-less `cimvocabcheck-cli` image (default) or the `cimxml-cli` image. The CI workflows call it on every push to `main` to publish the `:edge` tag; the release workflows call it on a release tag to publish `:X.Y.Z` and `:latest`. See [CIMVocabCheck CLI → Docker](/cimvocabcheck/cli#docker) and the [cimxml2jsonld Docker image](/cimxml-cli/usage#docker) for the images.
- **`deploy-docs.yml`** — builds and deploys this documentation site (Docusaurus) to GitHub Pages. It triggers on pushes to `main` that touch `docs/**` (or the workflow file itself), and also builds — but does not deploy — on pull requests touching the same paths, so a docs PR gets a build check without publishing.

## How the trains flow

```mermaid
graph TD
    subgraph "push / pull_request"
        PR["push or PR<br/>(path-filtered)"]
    end
    subgraph "git tag"
        TAG["tag &lt;product&gt;-vX.Y.Z"]
    end

    PR --> CI["&lt;product&gt;-ci<br/>lint · build · test"]
    CI -->|"push to main only"| SNAP["publish SNAPSHOT<br/>GitHub Packages"]

    TAG --> REL["&lt;product&gt;-release<br/>validate tag → set release version"]
    REL --> CENTRAL["Maven Central<br/>signed (GPG)"]
    REL --> GHPKG["GitHub Packages<br/>release"]
    REL --> GHREL["GitHub Release<br/>draft + binaries"]
    REL --> MKT["VS Marketplace · Open VSX<br/>JetBrains Marketplace<br/>(CIMNotebook only)"]

    classDef ci fill:#009EE0,stroke:#14162B,color:#fff;
    classDef rel fill:#E74890,stroke:#14162B,color:#fff;
    class CI,SNAP ci;
    class REL,CENTRAL,GHPKG,GHREL,MKT rel;
```

## CI trains (push / pull request)

### CIMXML CI (`cimxml-ci.yml`)
- **build-test** — `mvn -f cimxml/pom.xml clean verify` on Java 21.
- **publish-snapshot** — on push to `main`, computes the snapshot version and deploys the `-SNAPSHOT` JAR to **GitHub Packages**.

### CIMVocabCheck CI (`cimvocabcheck-ci.yml`)
- **lint** — compiler-warnings-as-errors, then Spotless/Checkstyle/SpotBugs/PMD (no tests, for fast feedback).
- **build-test** — checks out **submodules recursively** and runs `mvn -pl cimvocabcheck/core,cimvocabcheck/cli,cimvocabcheck/lsp -am clean verify` (which also builds cimxml). This is the authoritative run, including the ENTSO-E integration tests and coverage gates.
- **cli-jar** — builds the CLI fat JAR once and hands it to the three binding jobs as an artifact.
- **python-binding** / **rust-binding** / **dotnet-binding** — each runs that binding's suite against the CLI fat JAR with `CIMVOCABCHECK_TESTS_REQUIRE_ENGINE=1`, so an engine-backed suite cannot silently start skipping, on **Linux and Windows**. The .NET tests run on every framework the package targets (`net8.0` and `net10.0`). On Linux they also lint, type-check, verify the generated model still matches the schema, test the model generator, check the oldest supported Python and Rust, and dry-run the package build.
- **sbom** — regenerates the Maven SBOM and enforces the license allow-list + drift check (see below).
- **publish-snapshot** — on push to `main`, installs cimxml locally then deploys **`cimvocabcheck-core`** as a `-SNAPSHOT` to GitHub Packages. (The CLI and LSP are fat-JAR tools and are not deployed to registries.)
- **publish-edge-image** — on push to `main`, calls the reusable `docker-publish.yml` to build and push `ghcr.io/<owner>/cimvocabcheck-cli:edge`, so there is always a fresh schema-less CLI image to test against.

### cimxml2jsonld CI (`cimxml-cli-ci.yml`)
- **lint**: compiler-warnings-as-errors, then Spotless/Checkstyle/SpotBugs/PMD.
- **build-test**: checks out **submodules recursively** and runs `mvn -pl cimxml-cli -am clean verify`, including the integration tests with ENTSO-E data (ReliCapGrid and the application profiles library).
- **sbom**: the same Maven SBOM drift check as CIMVocabCheck CI, because `cimxml-cli` is part of the aggregate Maven SBOM.
- **publish-edge-image**: on push to `main`, publishes `ghcr.io/<owner>/cimxml-cli:edge`.

### CIMNotebook CI (`cimnotebook-ci.yml`)
- **typecheck-vscode** — ESLint, Prettier check, and TypeScript type-check (`npm run lint` / `format:check` / `compile`).
- **build-vsix** — sets versions, builds the LSP fat JAR from in-repo source, copies it into the extension, then `npm run bundle` + `vsce package`; uploads the VSIX as a build artifact.
- **build-intellij-plugin** — sets versions, builds the LSP fat JAR, runs `gradle spotlessCheck`, then `gradle buildPlugin`; uploads the plugin zip as an artifact.
- **sbom** — regenerates the VS Code + IntelliJ SBOMs and enforces the allow-list + drift check.

## Release trains (tag push)

Pushing an annotated tag in the form `<product>-vX.Y.Z` triggers that product's release workflow. Every release workflow first **validates the tag format** and derives the release version from it. The CIMVocabCheck release also rejects leading zeros (`v01.2.3`), which some of its registries would normalise and crates.io would reject.

- **CIMXML release** — publishes a **GPG-signed** JAR to **Maven Central** (Sonatype Central Portal, `-Pcentral-release`), publishes the release to **GitHub Packages**, and creates a **draft GitHub Release** with the JAR attached.
- **CIMVocabCheck release** — publishes signed **`cimvocabcheck-core`** to Maven Central and GitHub Packages, creates a draft GitHub Release with the **core, cli, and lsp** fat JARs attached, calls the reusable `docker-publish.yml` to push the **`cimvocabcheck-cli`** image to GHCR tagged **`:X.Y.Z` and `:latest`**, and publishes the three [language bindings](/cimvocabcheck/python) to **PyPI**, **NuGet** and **crates.io**. It pins the cimxml dependency to a released version (resolved from the newest `cimxml-v*` tag) so Maven Central never sees a SNAPSHOT reference.
- **CIMVocabCheck release candidate** — a tag `cimvocabcheck-vX.Y.Z-rc.N` runs the same workflow as a pre-release: the GitHub Release is marked as a pre-release, the image gets `:X.Y.Z-rc.N` but not `:latest`, and the bindings go out as `X.Y.ZrcN` on PyPI and `X.Y.Z-rc.N` on NuGet and crates.io, which installers skip unless asked for. Maven Central and GitHub Packages are skipped, because Central never deletes a version. RC tags are ignored by `compute-version.sh`, so they never become the base of the next snapshot or the version the docs and CIMNotebook pin.
- **cimxml2jsonld release**: builds the fat JAR and the distribution ZIP (start scripts in `bin/`), attaches both to a **draft GitHub Release** and pushes the **`cimxml-cli`** image to GHCR tagged **`:X.Y.Z` and `:latest`**. It is not published to Maven Central. Like CIMVocabCheck it pins cimxml to the newest `cimxml-v*` tag.
- **CIMNotebook release** — creates a draft GitHub Release with the **VSIX and IntelliJ zip**, publishes that same VSIX to the **Visual Studio Marketplace** and **Open VSX**, and publishes the plugin to the **JetBrains Marketplace** (`gradle publishPlugin`). Unlike CI, a release bundles the LSP at the **latest released cimvocabcheck version** (resolved from the newest `cimvocabcheck-v*` tag), mirroring how it pins its other dependencies.

:::note Cross-product dependency pinning at release time
CI builds use each component's own in-repo SNAPSHOT version. Releases instead pin cross-product
dependencies to the latest released tag **reachable from `HEAD`** (cimvocabcheck → cimxml;
cimnotebook → cimvocabcheck → cimxml), because Maven Central rejects SNAPSHOT references. The cimxml
dependency is **required**: a cimvocabcheck or cimnotebook release fails if no `cimxml-v*` tag
exists. The cimnotebook release resolves the bundled cimvocabcheck version with
`compute-version.sh cimvocabcheck --released` and falls back — with a warning — to the in-repo
`0.0.0-SNAPSHOT` LSP only until the first `cimvocabcheck-v*` tag exists.
:::

## Deployment environments and credentials

Every job that pushes to a registry outside GitHub runs in its own **GitHub environment**, so each
credential is scoped to the single job that needs it and the environment can carry its own
required reviewers, wait timer or tag restriction.

| Environment | Publishes | Authentication |
| --- | --- | --- |
| `Maven Central Deployment` | `cimvocabcheck-core`, `cimxml` | secrets: `CENTRAL_PORTAL_USERNAME`, `CENTRAL_PORTAL_PASSWORD`, `MAVEN_GPG_PRIVATE_KEY`, `MAVEN_GPG_PASSPHRASE` |
| `Pypi` | `cimvocabcheck` (Python) | **OIDC trusted publishing** — no stored credential |
| `nuget` | `Soptim.CimVocabCheck` | **OIDC trusted publishing** — plus the `NUGET_USER` variable |
| `crates` | `cimvocabcheck` (Rust) | **OIDC trusted publishing** — no stored credential |
| `Visual Studio Marketplace Deployment` | `cimnotebook` (VS Code) | **OIDC trusted publishing** — no stored credential |
| `Open VSX Registry Deployment` | `cimnotebook` (VS Code) | **OIDC trusted publishing** — no stored credential |

GitHub Packages and GHCR need no environment — they use the workflow's own `GITHUB_TOKEN`.

Requiring a reviewer on these environments is worth doing, because none of these registries lets
you take a published version back. An environment's approval is requested before its job starts.
For the bindings that comes after the build and the tests (see below), so the reviewer approves
something that has already passed; the Maven Central job builds inside its environment, so its
approval comes first.

### Trusted publishing

The three binding registries use **OIDC trusted publishing**: the job proves its identity to the
registry with a short-lived GitHub-issued token and receives a credential that expires in
minutes. Nothing long-lived is stored in the repository, so there is no token to rotate, leak or
scope wrongly. Each job therefore declares `permissions: id-token: write` — and repeats
`contents: read`, because job-level permissions *replace* the workflow default rather than adding
to it.

The **environment name is part of the published identity**. Each registry's policy is registered
against the repository, the workflow file *and* the environment, so a run from a different
workflow — or the same workflow outside that environment — cannot mint a credential.

Register one policy per registry, all pointing at `cimvocabcheck-release.yml`:

| Registry | Where | What to enter |
| --- | --- | --- |
| PyPI | project → Publishing | owner `SOPTIM`, repository `OpenCGMES`, workflow `cimvocabcheck-release.yml`, environment `Pypi` |
| NuGet.org | account → Trusted Publishing | policy owner (the user or organization that owns `Soptim.CimVocabCheck`), repository owner `SOPTIM`, repository `OpenCGMES`, workflow `cimvocabcheck-release.yml`, environment `nuget` |
| crates.io | crate → Settings → Trusted Publishing | repository `SOPTIM/OpenCGMES`, workflow `cimvocabcheck-release.yml`, environment `crates` |

NuGet additionally needs the repository (or `nuget` environment) **variable** `NUGET_USER`: the
nuget.org **username** (profile name, not the email address) of the person who created the
policy. It names a user even when an organization owns the policy, since the `NuGet/login` action
takes a user. That person must stay a member of the owning organization: nuget.org deactivates an
organization's policy when the user who created it leaves. `NUGET_USER` is not a credential; the
job checks it is set so a missing value fails by name rather than inside the token exchange.

:::note Bindings are built and tested before anything can publish
One **`build-bindings`** job, without `id-token` and outside every environment, builds the CLI fat
JAR **from the tag being released**, runs all three binding suites against it (a tag can point at
a commit CI never saw), and uploads the Python distributions, the NuGet package and the crate as
artifacts. The three **publish** jobs `need` it and only upload those artifacts. So:

- nothing that runs a dependency's code (pip, NuGet and cargo packages and their build scripts,
  the Maven build, the test suites) runs in a job that can mint a registry credential, as PyPA
  recommends for trusted publishing;
- a binding that fails to build or test stops all three publishes, instead of leaving the release
  half-published and needing a new tag.

cargo can only publish from a source tree, so the crates.io job packages the tag again with
`--no-verify`, which compiles nothing, and publishes only if the result is byte-identical to the
crate that was tested. The publish steps are also idempotent — `skip-existing` on PyPI,
`--skip-duplicate` on NuGet, and a crates.io version probe that also avoids minting a credential
when there is nothing to push — so re-running a release that failed half way is safe. PyPI
uploads additionally carry [PEP 740](https://peps.python.org/pep-0740/) attestations, which
trusted publishing signs.
:::

:::info Trusted publishing for the VS Code registries
The Visual Studio Marketplace and Open VSX jobs authenticate with **OIDC trusted publishing**, so
no registry token is stored in the repository. Each registry holds a policy that names this
repository, `cimnotebook-release.yml` and the job's GitHub environment
(`Visual Studio Marketplace Deployment`, `Open VSX Registry Deployment`). Renaming the workflow file
or an environment breaks publishing until the policy is updated. Both jobs skip a version the
registry already has, so re-running a partially failed release is safe.
:::

## Versioning

Two scripts under `scripts/` derive and apply versions from Git state, so versions are never hand-edited in poms for a release.

### `compute-version.sh <component> [--released]`
Prints the Maven version for `cimxml`, `cimvocabcheck`, `cimnotebook`, or `cimxml-cli`:

- On a tagged release push (`<component>-vX.Y.Z`) → prints `X.Y.Z`.
- Release candidate tags (`<component>-vX.Y.Z-rc.N`) are ignored in every mode.
- On any other ref → finds the last `<component>-v*` tag **reachable from `HEAD`** (`git tag
  --merged HEAD`), bumps the patch by one, and appends `-SNAPSHOT`. Falls back to `0.0.0-SNAPSHOT`
  when no tag exists.
- With `--released` → prints the newest released `<component>-v*` tag reachable from `HEAD` as-is
  (no patch bump, no `-SNAPSHOT`), again falling back to `0.0.0-SNAPSHOT`. This is what the
  cimnotebook release uses to pin the bundled cimvocabcheck version. The `--merged HEAD` filter
  matters: it ignores tags that are not ancestors of the commit being released, so a release never
  pins to a version that does not exist in its own history.

### `set-versions.sh <cimxml> [<cimvocabcheck>] [<cimnotebook>] [<cimxml-cli>]`
Applies the computed versions across every build file: the cimxml pom; the cimvocabcheck core/cli/lsp poms and their inter-module dependency properties (`ver.cimxml`, `ver.cimvocabcheck-core`); the cimnotebook plugin versions (`pluginVersion` in `gradle.properties`, `version` in `package.json`); and the cimxml-cli pom with its `ver.cimxml` property. Pass empty strings to skip the trains before the one you need, e.g. `set-versions.sh 1.0.1 "" "" 0.1.0`. The Gradle and npm toolchains strip the `-SNAPSHOT` suffix because they don't use Maven snapshot conventions. A cimnotebook build still needs a cimvocabcheck version because it bundles the LSP fat JAR. The language bindings follow the cimvocabcheck version in each ecosystem's own pre-release spelling: `X.Y.Z-SNAPSHOT` becomes `X.Y.Z.dev0` for PyPI and `X.Y.Z-dev` for Cargo and NuGet, and `X.Y.Z-rc.N` becomes `X.Y.ZrcN` for PyPI and stays as is for the other two.

The trains are versioned **independently** — `cimvocabcheck`, `cimnotebook` and `cimxml-cli` carry separate version numbers.

## Supply chain (SBOM + licenses)

Each release-able toolchain ships a committed **CycloneDX 1.6 SBOM** and a **THIRD-PARTY** attribution file, regenerated and drift-checked in CI:

| SBOM | Location | Owned by | Covers |
| --- | --- | --- | --- |
| Maven | `cimvocabcheck/sbom/maven/` | `cimvocabcheck-ci`, `cimxml-cli-ci` | cimxml + cimvocabcheck core/cli/lsp + cimxml-cli and shipped deps |
| VS Code | `cimnotebook/sbom/vscode/` | `cimnotebook-ci` | shipped npm deps |
| IntelliJ | `cimnotebook/sbom/intellij/` | `cimnotebook-ci` | IntelliJ Platform (2024.2) + LSP4IJ compile deps |

Regenerate them with `scripts/generate-sbom.sh` (run the relevant subset — `maven`, `vscode`, `intellij`, or no args for all three). Each CI `sbom` job:

1. **License gate** — fails if any dependency uses a license that is not on the reviewed open-source allow-list (or has no detectable license). The allow-list lives in the root `pom.xml` (`license-maven-plugin`) for Maven and in `scripts/check-sbom-licenses.py` for npm/Gradle.
2. **Drift check** — `git diff --exit-code` against the committed SBOMs; fails if dependencies changed without regenerating.

:::warning Regenerate SBOMs when you change dependencies
Any change to a `pom.xml` version, `package.json`/`package-lock.json`, or the `platformVersion`/`lsp4ijVersion` properties means you must re-run `scripts/generate-sbom.sh` and commit the result in the same change — otherwise the drift check fails CI. See the SBOM READMEs under `cimvocabcheck/sbom/` and `cimnotebook/sbom/`.
:::
