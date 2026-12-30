---
title: IntelliJ
sidebar_position: 3
---

import JetBrainsInstall from '@site/src/components/MarketplaceInstall/JetBrainsInstall';

# CIMNotebook for IntelliJ

The IntelliJ plugin gives you real-time SPARQL and SHACL validation against CIM / CGMES schema
profiles directly in IntelliJ-platform IDEs. It is a thin client around
[CIMLangServer](/cimvocabcheck/language-server), wired into the IDE through the
[LSP4IJ](https://plugins.jetbrains.com/plugin/23257-lsp4ij) LSP client.

## Requirements

- **IntelliJ IDEA (or any IntelliJ-platform IDE) 2024.2 or later.** The plugin launches the
  language server on the IDE's bundled Java runtime, which is Java 21+ from 2024.2 onward.
- **[LSP4IJ](https://plugins.jetbrains.com/plugin/23257-lsp4ij)** — a required dependency,
  installed automatically from the Marketplace.
- **Java 21 or later.** By default the IDE's own runtime is used; you can override this in settings.

## Install

Install **CIMNotebook** from the
[**JetBrains Marketplace**](https://plugins.jetbrains.com/plugin/32789-cimnotebook) — inside the IDE
open **Settings → Plugins → Marketplace**, search for **CIMNotebook**, and click **Install**. LSP4IJ
is a required dependency, and IntelliJ installs it automatically as part of a Marketplace install.

<JetBrainsInstall pluginId={32789} />

:::warning Installing from disk
If you install CIMNotebook from a downloaded `.zip` (**Install Plugin from Disk**), IntelliJ does
**not** resolve Marketplace dependencies — install **LSP4IJ** manually first (**Settings → Plugins
→ Marketplace** → search "LSP4IJ").
:::

After install, point CIMNotebook at your CGMES profiles via an
[`opencgmes.jsonc`](/cimvocabcheck/configuration) (run **Tools → CIMNotebook: Create Config File** to
scaffold one) or a `# [endpoint=...]` directive in the query. Without a schema, validation is
syntax-only — there is no bundled default schema. Then open any `.rq`, `.sparql`, `.ttl`, or
`.shacl` file: the server starts, loads the schema in the background, and begins validating.

## Features

### Syntax highlighting

Lexer-based highlighting for **SPARQL** (`.rq`, `.sparql`) and **SHACL / Turtle** (`.ttl`,
`.shacl`).

:::note The `.ttl` extension
The SHACL file type deliberately claims the generic `.ttl` extension, since ENTSO-E and most tooling
ship SHACL shapes as plain Turtle. If another installed plugin already owns `.ttl`, add the
association under **Settings → Editor → File Types → SHACL**.
:::

### Real-time diagnostics

Every open document is validated against the loaded schema; findings appear as inline underlines —
unknown classes and properties, syntax errors, domain/range mismatches, datatype conflicts, and
invalid SHACL cardinalities. The full list of codes and severities is on the
[Validation checks](/cimvocabcheck/validation-checks) page.

![CIMNotebook diagnostics on a SPARQL query in IntelliJ](/img/cimnotebook/intellij-diagnostics.png)

### Hover documentation

Hover over any CIM term (e.g. `cim:ACLineSegment`) to see its full IRI, its `rdfs:label` and
`rdfs:comment`, and its `rdfs:domain` / `rdfs:range` and declaring profile(s) — read straight from
the loaded schema.

### Auto-completion

Typing `:` after a prefix (e.g. `cim:`) triggers completion suggestions for all classes and
properties in the loaded schema. In object position after an enumeration-ranged property, the
enumeration's members are suggested (e.g. `cim:WindGenUnitKind.offshore`).

![CIMNotebook completion list after typing cim: in IntelliJ](/img/cimnotebook/intellij-completion.png)

### Go to definition

`Ctrl+Click` / `Cmd+Click` (or `Ctrl+B` / `Cmd+B`) on any CIM IRI jumps to its declaration line in
the source `.rdf` or `.ttl` profile file.

A CIM term is usually declared in **several profiles**. All of them are offered, in IntelliJ's own
**Choose Declaration** popup, ordered by profile version IRI so the same one is on top every time.
For a schema loaded from a SPARQL endpoint, where there is no source file, each profile's triples
are fetched and opened as a generated read-only Turtle document.

When the schema comes from [RDFArchitect](#live-workspaces) there are no schema files either, and
RDFArchitect is where the model is edited, so `Ctrl+Click` **shows the term in the RDFArchitect
tool window** instead of opening a document — nothing is written to disk. A class opens itself; an
attribute, association or enum entry opens the class that declares it, with the row highlighted.
A term declared in several profiles still offers the choice first, and the tool window opens on the
profile you picked rather than on whichever schema RDFArchitect happens to find the term in first.

### Workspace symbol search

Use **Go to Symbol** (`Ctrl+Alt+Shift+N` on Windows/Linux, `Cmd+Option+O` on macOS) and type a CIM
class or property name to navigate to any schema term. Matching is partial and case-insensitive —
`aclineseg` matches `ACLineSegment`.

### RDFArchitect tool window

[RDFArchitect](https://github.com/SOPTIM/RDFArchitect) is SOPTIM's open-source web editor for RDFS
schemas with CIM extensions. The **RDFArchitect** tool window (also reachable via **Tools →
CIMNotebook: Open RDFArchitect**) embeds a running RDFArchitect instance in the IDE's built-in
browser (JCEF), so you can browse and edit the schema diagrams next to your queries. The tool
window's title bar has **Send Schema**, **Reconnect Session**, **Reload** and **Open in Browser**
actions; if the IDE runtime does not support JCEF, the tool window offers the system browser
instead.

RDFArchitect is not bundled, and the integration needs **RDFArchitect 2.0 or later**, whose
[public API](https://github.com/SOPTIM/RDFArchitect/blob/main/docs/content/reference/public-api.md)
it is built on. Point
the **RDFArchitect URL** setting at a local
[docker-compose](https://github.com/SOPTIM/RDFArchitect#quickstart) instance (e.g. `http://localhost:3000`)
or a hosted deployment.

Right-click a CIM term in a SPARQL query or SHACL shape and choose **Open in RDFArchitect** to jump
straight to it: the term under the caret is resolved to its full IRI by the language server, and
RDFArchitect opens the matching model element (`/mainpage?class=<iri>`). It works for every kind of
term a query names — a class such as `cim:ACLineSegment` opens that class and its package diagram,
while an attribute, association or enum entry such as `cim:ACLineSegment.r` opens the class that
**declares** it and highlights that row in the class editor. Terms are looked up across the schemas
loaded in the RDFArchitect session, so import your profiles there once (or load a shared snapshot)
and the jump works from then on.

When the schema itself comes from RDFArchitect — `rdfArchitect` in
[`opencgmes.jsonc`](/cimvocabcheck/configuration#rdfarchitect), or a `# [rdfarchitect=...]` directive
— plain `Ctrl+Click` does the same thing, no right-click needed, and both ask which profile to open
a term declared in several. The right-click action stays available everywhere, including for projects
whose schema comes from files.

:::note
Because a property is declared once, jumping to an inherited attribute opens the superclass that
declares it — `cim:Conductor.length` opens `Conductor`, even when you were reading `ACLineSegment`.
:::

The import itself can be automated too: **CIMNotebook: Send Schema to RDFArchitect** asks
the language server for the workspace's configured schema files (the `opencgmes.jsonc`
`schemas`/`schemasDirectory`), imports them into RDFArchitect as a workspace, and opens the result
in the tool window. The workspace is named after the config file's
directory. After that, **Open in RDFArchitect** finds every term of your profiles without any
manual import. It is available from **Tools** and from the RDFArchitect tool window's toolbar.

While it runs, the background task in the status bar shows which file is being imported and how many are done, and
cancelling it stops the import after the current file. RDFArchitect normally asks how to handle
namespace prefixes that clash; CIMNotebook answers for you by keeping each prefix with the namespace
the workspace (or else the first file) binds it to, and imports the other namespaces without a
prefix. Those decisions, and anything RDFArchitect stored but could not carry over as the file had
it, are reported in a notification (and in the IDE log) once the schema is sent.

When a session is connected (see below), the schema is imported into the tool window's own session
and stays **editable** there — so changes you make to it are picked up live by validation. Without a
connection it is imported read-only and bridged in as a snapshot.

A workspace of that name already in the connected session is **never overwritten**: it is your
working copy, edited in RDFArchitect and read by validation, and RDFArchitect would add the files
next to its schemas rather than replace them. **Send Schema** then says so and offers to show the
workspace instead. To start over from the schema files, delete the workspace in RDFArchitect and
send again.

The same goes for an import into the connected session that was cancelled, or in which RDFArchitect
could not read some of the files: it keeps the schemas it did read. The message names the workspace
and offers to show it; delete it in RDFArchitect, fix the files and send again.

You are not expected to remember to run it. When the tool window opens, CIMNotebook checks what
RDFArchitect has of this project's schema and offers to send it:

| Situation                                                          | What you get                        |
| ------------------------------------------------------------------ | ----------------------------------- |
| connected, and the session already has the workspace                | nothing — it is your working copy   |
| nothing sent yet, or what was sent is gone (the instance restarted) | *"…schema is not in RDFArchitect yet. Import it?"* |
| not connected, and the schema files changed since the last send     | *"…schema changed since it was sent. Update it?"*  |
| the schema is there and unchanged                                   | nothing                              |

The dialog's third button, **Never for This Project**, is remembered in the project's properties,
so a project you always import by hand stays quiet. When the offer follows an **Open in
RDFArchitect** that could not find its term, the import lands on that term afterwards.

An **Update** without a connected session is safe: every send without one goes to a fresh session
and a new snapshot, so nothing is merged into the previous one. The changed-schema check compares
the *files on disk* with what was last sent, so it asks about edits made **here**, never about edits
made in RDFArchitect — those are not a reason to re-import, and with a connected session they are
picked up live anyway.

### Live workspaces

RDFArchitect keeps one working copy **per browser session** and never publishes it, so the workspaces
in the tool window are invisible to anything outside that session. The plugin bridges this: the tool
window is its own JCEF browser, so the plugin reads that session directly and hands it to the
language server. `"rdfArchitect": "<workspace>"` in
[`opencgmes.jsonc`](/cimvocabcheck/configuration#rdfarchitect) then validates against that workspace
**as you edit it** — add a class in the tool window and the next validation knows it. No setting on
the RDFArchitect side is needed (unlike the VS Code webview, which is a third-party iframe).

Reading the model from RDFArchitect also changes what `Ctrl+Click` does: with no schema files to
open, terms navigate into the tool window (see [Go to definition](#go-to-definition)).

The connection is remembered per project and restored on IDE start, so validation keeps working
without reopening the tool window — a backend session outlives the browser that created it, though
not a restart of RDFArchitect itself. **Reconnect Session** on the tool window's toolbar re-reads it.

The connection belongs to the instance the **RDFArchitect URL** setting names. Changing or clearing
the setting ends it, and queries are only checked for syntax until a session of the new instance is
connected: hide and show the tool window for that.

The session id grants access to that session, so it is treated as a credential: it lives in the
IDE's password safe and in the language server's memory, never in `opencgmes.jsonc`, which only ever
holds the workspace name. The project's properties keep only the URL of the instance you were
connected to.

:::info An instance behind a private CA
The plugin's own calls go through the IDE's certificate manager, so a certificate you accepted in
**Settings → Tools → Server Certificates** — or that the IDE trusts through the system store — is
enough for them.

The **language server runs in its own JVM** and does not share that trust, so the plugin points it
at the machine's certificates when it can: the system root store on Windows, and
`/etc/ssl/certs/java/cacerts` on Debian/Ubuntu, which the system keeps in sync. That is done only
when the RDFArchitect URL is an `https` one, since pointing the JVM at the system store *replaces*
its own list. **macOS is the exception** — a JVM cannot be pointed at the Keychain safely from here,
so add the CA to the JDK's `cacerts` or name a truststore under **Settings → Tools → CIMNotebook →
Java arguments**:

```
-Djavax.net.ssl.trustStore=/path/to/truststore.jks -Djavax.net.ssl.trustStorePassword=changeit
```

A truststore you configure always wins over the automatic one. If a handshake still fails, the
language server says so in those terms instead of only surfacing a PKIX error.

Changing any of these settings restarts the language server, so the new certificates apply at once.
:::

## Settings

Under **Settings / Preferences → Tools → CIMNotebook**. Schema configuration itself lives in
[`opencgmes.jsonc`](/cimvocabcheck/configuration), not here.

| Setting             | Default         | Description                                                                                                    |
| ------------------- | --------------- | ------------------------------------------------------------------------------------------------------------- |
| **Server JAR**      | _(bundled)_     | Absolute path to `cimvocabcheck-lsp.jar`. Leave empty to use the JAR bundled with the plugin.                 |
| **Java executable** | _(IDE runtime)_ | Java executable used to launch the language server. Must be Java 21+. Leave empty to use the IDE's own runtime. |
| **JVM arguments**   | _(none)_        | Extra JVM arguments passed before `-jar`, e.g. `-Xmx512m`.                                                     |
| **RDFArchitect URL** | _(unset)_      | URL of a running RDFArchitect instance shown in the RDFArchitect tool window.                                  |

## Building from source

The plugin bundles the language server JAR, which is built by the `cimvocabcheck-lsp` Maven module:

```bash
# 1. Build the language server fat JAR
mvn -f ../../cimvocabcheck/lsp/pom.xml package -DskipTests

# 2. Build the plugin (copies the JAR into the plugin and zips it)
./gradlew buildPlugin

# 3. (Optional) Run the IntelliJ Plugin Verifier
./gradlew verifyPlugin
```

The resulting plugin zip is written to `build/distributions/`.

## Troubleshooting

Common IntelliJ issues — no diagnostics, Java not found, the `.ttl` file-type conflict, and the
server failing to start (use LSP4IJ's **Language Servers** tool window) — are collected on the
[Troubleshooting](/cimnotebook/troubleshooting) page.
