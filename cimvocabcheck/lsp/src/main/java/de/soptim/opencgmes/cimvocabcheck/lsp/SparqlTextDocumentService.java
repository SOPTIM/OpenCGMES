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

package de.soptim.opencgmes.cimvocabcheck.lsp;

import de.soptim.opencgmes.cimvocabcheck.core.DefaultPrefixes;
import de.soptim.opencgmes.cimvocabcheck.core.ExemptVocabulary;
import de.soptim.opencgmes.cimvocabcheck.core.SourceLocator;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationAnnotation;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationApi;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationCode;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationResult;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationSeverity;
import de.soptim.opencgmes.cimvocabcheck.core.StandardVocabulary;
import de.soptim.opencgmes.cimvocabcheck.core.VersionIri;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfArchitectSource;
import de.soptim.opencgmes.cimvocabcheck.core.schema.SchemaIndex;
import de.soptim.opencgmes.cimvocabcheck.core.shacl.EmbeddedSourceMapper;
import de.soptim.opencgmes.cimvocabcheck.core.shacl.EmbeddedSparql;
import de.soptim.opencgmes.cimvocabcheck.core.shacl.ShaclValidationResult;
import de.soptim.opencgmes.cimvocabcheck.lsp.notebook.NotebookConfigLoader;
import de.soptim.opencgmes.cimvocabcheck.lsp.notebook.NotebookConnection;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.shared.PrefixMapping;
import org.apache.jena.vocabulary.RDF;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handles text-document lifecycle events and drives SPARQL validation.
 *
 * <p>Validation is debounced (300 ms) so rapid keystrokes don't flood the validator.
 */
final class SparqlTextDocumentService implements TextDocumentService {

  private static final Logger LOG = LoggerFactory.getLogger(SparqlTextDocumentService.class);
  private static final long DEBOUNCE_MS = 300;

  private final SchemaManager schemaManager;
  private final NotebookDefaults notebookDefaults;
  private final AtomicReference<LanguageClient> client = new AtomicReference<>();

  /** Whether a document is validated as SPARQL or as SHACL/Turtle. */
  enum Kind {
    SPARQL,
    SHACL
  }

  /** Current text content for each open document URI. */
  private final Map<String, String> documents = new ConcurrentHashMap<>();

  /**
   * Classification per open document URI, captured at {@code didOpen}. {@code didChange} does not
   * carry a languageId, so it must be remembered here rather than recomputed per keystroke.
   */
  private final Map<String, Kind> kinds = new ConcurrentHashMap<>();

  /** Pending debounced validation task per URI. */
  private final Map<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();

  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "sparql-validator");
            t.setDaemon(true);
            return t;
          });

  /** Generates go-to-definition "peek" documents for terms hosted on a remote endpoint. */
  private final EndpointDefinitionPeek endpointPeek =
      new EndpointDefinitionPeek(Duration.ofSeconds(15));

  SparqlTextDocumentService(SchemaManager schemaManager, NotebookDefaults notebookDefaults) {
    this.schemaManager = schemaManager;
    this.notebookDefaults = notebookDefaults;
  }

  void setClient(LanguageClient client) {
    this.client.set(client);
  }

  // ---- TextDocumentService ---------------------------------------------------------------

  @Override
  public void didOpen(DidOpenTextDocumentParams params) {
    String uri = params.getTextDocument().getUri();
    String text = params.getTextDocument().getText();
    String languageId = params.getTextDocument().getLanguageId();
    Kind kind = classify(uri, languageId);
    if (kind != null) {
      documents.put(uri, text);
      kinds.put(uri, kind);
      scheduleValidation(uri, text);
    }
  }

  @Override
  public void didChange(DidChangeTextDocumentParams params) {
    String uri = params.getTextDocument().getUri();
    // didChange carries no languageId; rely on the classification captured at didOpen.
    if (!kinds.containsKey(uri)) {
      return;
    }
    var changes = params.getContentChanges();
    if (changes == null || changes.isEmpty()) {
      return;
    }
    // TextDocumentSyncKind.Full: each change carries the complete new text.
    String text = changes.get(changes.size() - 1).getText();
    documents.put(uri, text);
    scheduleValidation(uri, text);
  }

  @Override
  public void didClose(DidCloseTextDocumentParams params) {
    String uri = params.getTextDocument().getUri();
    documents.remove(uri);
    kinds.remove(uri);
    cancelPending(uri);
    publishDiagnostics(uri, List.of()); // clear squiggles
  }

  @Override
  public void didSave(DidSaveTextDocumentParams params) {
    String uri = params.getTextDocument().getUri();
    String text = documents.get(uri);
    if (text != null) {
      scheduleValidation(uri, text);
    }
  }

  @Override
  public CompletableFuture<Hover> hover(HoverParams params) {
    try {
      return CompletableFuture.completedFuture(computeHover(params));
    } catch (Exception e) {
      LOG.error("Hover error for {}: {}", params.getTextDocument().getUri(), e.getMessage(), e);
      return CompletableFuture.completedFuture(null);
    }
  }

  @Override
  public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>>
      definition(DefinitionParams params) {
    try {
      String uri = params.getTextDocument().getUri();
      String text = documents.get(uri);
      if (text == null) {
        return noDefinition();
      }

      int line = params.getPosition().getLine();
      int col = params.getPosition().getCharacter();
      PrefixMapping prefixes = extractPrefixes(text);
      Node term = termAtPosition(text, line, col, prefixes);
      if (term == null || !term.isURI()) {
        return noDefinition();
      }

      Path docDir = documentDir(uri);
      SchemaSource source = schemaManager.schemaSourceOf(effectiveEndpoints(uri, text), docDir);

      // RDFArchitect document: the model lives in a browser session, so there is no file to jump
      // to. Each declaring profile gets a virtual link instead, which the editors resolve by
      // showing the term in their RDFArchitect view — nothing is written to disk.
      var rdfArchitect = schemaManager.rdfArchitectRefFor(source, docDir);
      if (rdfArchitect.isPresent()) {
        return definitionsAt(rdfArchitectDefinitions(term, source, docDir, rdfArchitect.get()));
      }

      // Endpoint document: resolve against the endpoint schema, never the workspace/bundled
      // files. A local-file endpoint has a real source file to jump to, via the same
      // DefinitionIndex mechanism as a workspace schema; a remote SPARQL endpoint has none, so
      // the term's triples are fetched and opened as a generated read-only Turtle "peek" instead.
      if (source != null) {
        var rsOpt = schemaManager.resolveFrom(source, docDir);
        if (rsOpt.isEmpty() || !termKnown(rsOpt.get().api().schemaIndex(), term)) {
          return noDefinition();
        }
        ResolvedSchema rs = rsOpt.get();
        if (rs.definitionIndex() != null) {
          return definitionsAt(rs.definitionIndex().locationsOf(term));
        }
        // No DefinitionIndex means the schema came from a remote SPARQL endpoint.
        return definitionsAt(
            endpointPeek.locationsFor(source.remoteUrl(), term.getURI(), peekProfiles(term, rs)));
      }

      // Workspace document: jump into the local RDFS source file.
      var wsOpt = schemaManager.workspaceSchemaFor(docDir);
      if (wsOpt.isEmpty() || wsOpt.get().definitionIndex() == null) {
        return noDefinition();
      }
      return definitionsAt(wsOpt.get().definitionIndex().locationsOf(term));
    } catch (Exception e) {
      LOG.error(
          "Definition error for {}: {}", params.getTextDocument().getUri(), e.getMessage(), e);
      return noDefinition();
    }
  }

  private static CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>>
      noDefinition() {
    return CompletableFuture.completedFuture(Either.forLeft(List.of()));
  }

  /**
   * Wraps the declarations of a term as the result of a {@code textDocument/definition} request.
   * More than one means the term is declared in more than one profile, and the editor offers the
   * choice — VS Code as a peek list, IntelliJ as a "Choose Declaration" popup.
   */
  private static CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>>
      definitionsAt(List<Location> locations) {
    return CompletableFuture.completedFuture(
        Either.<List<? extends Location>, List<? extends LocationLink>>forLeft(locations));
  }

  /**
   * The declarations of a term whose schema comes from RDFArchitect: one link opening it there per
   * profile declaring it, or none when the schema has not loaded or does not know the term.
   */
  private List<Location> rdfArchitectDefinitions(
      Node term, SchemaSource schemaSource, Path docDir, SchemaManager.RdfArchitectRef ref) {
    ResolvedSchema schema = schemaManager.resolveFrom(schemaSource, docDir).orElse(null);
    if (schema == null || !termKnown(schema.api().schemaIndex(), term)) {
      return List.of();
    }
    String baseUrl = ref.source() == null ? null : ref.source().baseUrl();
    var locations = new ArrayList<Location>();
    for (VersionIri profile : declaringProfiles(schema.api().schemaIndex(), term)) {
      var target =
          new RdfArchitectTermLink.Target(
              baseUrl,
              workspaceOf(ref),
              schema.profileGraphs().get(profile),
              snapshotOf(ref),
              shortProfileIri(profile.iri()));
      locations.add(RdfArchitectTermLink.locationFor(term.getURI(), target));
    }
    return List.copyOf(locations);
  }

  /** Whether {@code term} is declared as a class, property, or enum member in the schema index. */
  private static boolean termKnown(SchemaIndex index, Node term) {
    return !index.findClass(term).isEmpty()
        || !index.findProperty(term).isEmpty()
        || !index.findEnumMember(term).isEmpty();
  }

  /**
   * The profiles declaring {@code term}, in a stable order. A term is a class, a property, or an
   * enumeration member — never more than one — so the three lookups concatenate cleanly.
   */
  private static List<VersionIri> declaringProfiles(SchemaIndex index, Node term) {
    var profiles = new ArrayList<VersionIri>(index.findClass(term));
    profiles.addAll(index.findProperty(term));
    profiles.addAll(index.findEnumMember(term));
    return DefinitionIndex.orderedProfiles(profiles);
  }

  /** The per-profile peek targets for an endpoint term, or empty when the graphs are unknown. */
  private static List<EndpointDefinitionPeek.ProfileGraph> peekProfiles(
      Node term, ResolvedSchema schema) {
    var targets = new ArrayList<EndpointDefinitionPeek.ProfileGraph>();
    for (VersionIri profile : declaringProfiles(schema.api().schemaIndex(), term)) {
      String graph = schema.profileGraphs().get(profile);
      if (graph != null) {
        targets.add(new EndpointDefinitionPeek.ProfileGraph(shortProfileIri(profile.iri()), graph));
      }
    }
    return targets;
  }

  @Override
  public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(
      CompletionParams params) {
    try {
      return CompletableFuture.completedFuture(Either.forLeft(computeCompletions(params)));
    } catch (Exception e) {
      LOG.error(
          "Completion error for {}: {}", params.getTextDocument().getUri(), e.getMessage(), e);
      return CompletableFuture.completedFuture(Either.forLeft(List.of()));
    }
  }

  private List<CompletionItem> computeCompletions(CompletionParams params) {
    String uri = params.getTextDocument().getUri();
    String text = documents.get(uri);
    if (text == null) {
      return List.of();
    }
    var indexOpt = documentSchemaIndex(uri, text);
    if (indexOpt.isEmpty()) {
      return List.of();
    }
    int line = params.getPosition().getLine();
    int col = params.getPosition().getCharacter();
    return buildCompletionItems(text, line, col, indexOpt.get());
  }

  /**
   * Full IRI of the schema term at the given position in an open document, or {@code null} when the
   * document is not open or no term is under the cursor. Uses the same term extraction and prefix
   * resolution as hover and go-to-definition. Backs the {@code cimvocabcheck.termInfo} workspace
   * command, which editor integrations use to link a term to external tools (e.g. "Open in
   * RDFArchitect").
   */
  String termIriAt(String uri, int line, int character) {
    String text = documents.get(uri);
    if (text == null) {
      return null;
    }
    Node term = termAtPosition(text, line, character, extractPrefixes(text));
    return term != null && term.isURI() ? term.getURI() : null;
  }

  /**
   * A schema term named in a document, with the source range of the token that names it.
   *
   * @param line zero-based line
   * @param startCharacter zero-based column of the token's first character
   * @param endCharacter zero-based column just past the token's last character
   * @param iri the full IRI the token resolves to
   * @param profiles the profiles declaring the term, so the editor can offer the choice when there
   *     is more than one; empty while the schema is still loading
   */
  record TermRange(
      int line, int startCharacter, int endCharacter, String iri, List<TermProfile> profiles) {}

  /**
   * One profile a term is declared in, and the RDFArchitect schema holding that profile.
   *
   * @param label how the profile should read in the editor's chooser
   * @param schema the schema to open the term in
   */
  record TermProfile(String label, String schema) {}

  /**
   * The RDFArchitect instance behind a document, and the terms it names.
   *
   * @param baseUrl the instance to open terms in, or {@code null} when the config names a workspace
   *     without saying where it lives — the editor knows which instance it is showing
   * @param workspace the workspace to open terms in, or {@code null} when the schema is read from a
   *     snapshot link that does not name the workspace, and the snapshot has not been read yet
   * @param snapshot the snapshot the schema is read from, or {@code null} for a live workspace; the
   *     editor loads it before opening a term, since its own session may never have loaded it
   */
  record RdfArchitectTerms(
      String baseUrl, String workspace, String snapshot, List<TermRange> terms) {}

  /**
   * The terms of an open document that should navigate into RDFArchitect, or empty when the
   * document's schema does not come from RDFArchitect at all.
   *
   * <p>Backs the {@code cimvocabcheck.rdfArchitectTerms} workspace command. A document validated
   * against RDFArchitect has no schema files to jump to, so plain go-to-definition has nothing to
   * offer; editor integrations turn these ranges into links that open the term in the RDFArchitect
   * view instead.
   *
   * <p>Terms are filtered against the loaded schema where it is available, so a link only appears
   * on something RDFArchitect can actually show. While the schema is still loading, every
   * term-shaped token outside the standard vocabularies is offered instead — RDFArchitect answering
   * "not found" is a better outcome than a document that has no links because it was opened a
   * moment too early.
   *
   * <p>Each term also carries the profiles declaring it. A CIM term is routinely declared in
   * several, and without saying which one to open, RDFArchitect shows whichever schema it happens
   * to find the term in first.
   */
  Optional<RdfArchitectTerms> rdfArchitectTerms(String uri) {
    String text = documents.get(uri);
    if (text == null) {
      return Optional.empty();
    }
    Path docDir = documentDir(uri);
    SchemaSource schemaSource = schemaManager.schemaSourceOf(effectiveEndpoints(uri, text), docDir);
    var refOpt = schemaManager.rdfArchitectRefFor(schemaSource, docDir);
    if (refOpt.isEmpty()) {
      return Optional.empty();
    }
    SchemaManager.RdfArchitectRef ref = refOpt.get();
    ResolvedSchema schema = schemaManager.resolveFrom(schemaSource, docDir).orElse(null);
    String baseUrl = ref.source() == null ? null : ref.source().baseUrl();
    return Optional.of(
        new RdfArchitectTerms(
            baseUrl, workspaceOf(ref), snapshotOf(ref), schemaTermsIn(text, schema)));
  }

  /**
   * The workspace a term should be opened in: the one the reference names, or for a snapshot link
   * the {@code SNAPSHOT_…} workspace it loads as, once it was read. Without it, RDFArchitect 2.0
   * may open the term in the working copy the snapshot was taken from.
   */
  private static String workspaceOf(SchemaManager.RdfArchitectRef ref) {
    if (ref.source() == null) {
      return ref.ref(); // unresolved, so a bare name — a URL would have parsed
    }
    return ref.source().workspace();
  }

  /**
   * The snapshot a term's schema was read from, or {@code null} for a live workspace.
   *
   * <p>The language server loads a snapshot into a session of its own, never the editor's, so
   * opening a term needs the snapshot loaded there too: a deep link through {@code ?snapshot=}
   * loads it first.
   */
  private static String snapshotOf(SchemaManager.RdfArchitectRef ref) {
    if (ref.source() == null) {
      // Unresolved, so a bare name — which, for a loaded snapshot's, carries its token.
      return RdfArchitectSource.snapshotTokenOf(ref.ref());
    }
    return ref.source().snapshot();
  }

  /**
   * Scans a document for the tokens that name a schema term: {@code <full IRI>} and {@code
   * prefix:local} names whose prefix is declared. Prefix and base declarations are skipped — the
   * IRI on such a line is a namespace, not a term.
   *
   * @param schema the schema to accept terms against and read their profiles from, or {@code null}
   *     to accept every term-shaped token outside the standard vocabularies
   */
  static List<TermRange> schemaTermsIn(String text, ResolvedSchema schema) {
    PrefixMapping prefixes = extractPrefixes(text);
    List<TermRange> terms = new ArrayList<>();
    String[] lines = text.split("\n", -1);
    for (int ln = 0; ln < lines.length; ln++) {
      String src = lines[ln];
      if (DECLARATION_LINE.matcher(src).find()) {
        continue;
      }
      int i = 0;
      while (i < src.length()) {
        char c = src.charAt(i);
        if (c == '<') {
          int gt = closingAngle(src, i);
          if (gt < 0) { // a comparison operator, not an IRI
            i++;
            continue;
          }
          addTerm(terms, src, ln, i, gt + 1, i + 1, prefixes, schema);
          i = gt + 1;
        } else if (isNameChar(c)) {
          int end = i;
          while (end < src.length() && isNameChar(src.charAt(end))) {
            end++;
          }
          addTerm(terms, src, ln, i, end, i, prefixes, schema);
          i = end;
        } else {
          i++;
        }
      }
    }
    return terms;
  }

  /**
   * The index of the {@code >} closing an IRI opened at {@code lt}, or {@code -1} when that {@code
   * <} opens no IRI — the same rule {@link #termAtPosition} applies, so the two agree on what a
   * {@code <} in {@code FILTER(?a < 5 && ?b > 3)} is.
   */
  private static int closingAngle(String src, int lt) {
    for (int i = lt + 1; i < src.length(); i++) {
      char c = src.charAt(i);
      if (c == '>') {
        return i;
      }
      if (Character.isWhitespace(c) || c == '<') {
        return -1;
      }
    }
    return -1;
  }

  /**
   * Resolves the token spanning {@code [start,end)} of {@code src} — the text of line {@code line}
   * — and keeps it if it names a schema term.
   */
  private static void addTerm(
      List<TermRange> terms,
      String src,
      int line,
      int start,
      int end,
      int resolveAt,
      PrefixMapping prefixes,
      ResolvedSchema schema) {
    Node term = termInLine(src, resolveAt, prefixes);
    if (term == null || !term.isURI()) {
      return;
    }
    SchemaIndex index = schema == null ? null : schema.api().schemaIndex();
    boolean accepted = index != null ? termKnown(index, term) : isModelTerm(term);
    if (accepted && hasLocalName(term.getURI())) {
      terms.add(new TermRange(line, start, end, term.getURI(), termProfiles(term, schema)));
    }
  }

  /**
   * The profiles declaring {@code term} and the graph each lives in, or empty when the schema has
   * not loaded (or came from somewhere with no graphs to name).
   */
  private static List<TermProfile> termProfiles(Node term, ResolvedSchema schema) {
    if (schema == null || schema.profileGraphs().isEmpty()) {
      return List.of();
    }
    var found = new ArrayList<TermProfile>();
    for (VersionIri profile : declaringProfiles(schema.api().schemaIndex(), term)) {
      String graph = schema.profileGraphs().get(profile);
      if (graph != null) {
        found.add(new TermProfile(shortProfileIri(profile.iri()), graph));
      }
    }
    return List.copyOf(found);
  }

  /** A prefix, base, or {@code @prefix} declaration, whose IRI names a namespace, not a term. */
  private static final Pattern DECLARATION_LINE = Pattern.compile("(?i)^\\s*(@?prefix|@?base)\\b");

  /**
   * Whether a term could be part of a curated model, i.e. is neither in a closed standard
   * vocabulary ({@code rdf}, {@code rdfs}, {@code owl}, {@code sh}) nor in an open annotation
   * namespace ({@code xsd}, {@code dcterms}, …). Used only while the schema is loading; once it is
   * loaded, membership in the schema itself is the test.
   */
  private static boolean isModelTerm(Node term) {
    return !StandardVocabulary.isClosedNamespace(term)
        && !StandardVocabulary.isXsdNamespace(term)
        && !ExemptVocabulary.isOpenNamespace(term);
  }

  /**
   * Whether an IRI ends in a name — a {@code #} or {@code /} with something after it. A token that
   * does not is a namespace or an opaque identifier, never a term RDFArchitect could show.
   */
  private static boolean hasLocalName(String iri) {
    int sep = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
    return sep >= 0 && sep + 1 < iri.length();
  }

  private Hover computeHover(HoverParams params) {
    String uri = params.getTextDocument().getUri();
    String text = documents.get(uri);
    if (text == null) {
      return null;
    }

    var indexOpt = documentSchemaIndex(uri, text);
    if (indexOpt.isEmpty()) {
      return null;
    }

    SchemaIndex index = indexOpt.get();
    int line = params.getPosition().getLine();
    int col = params.getPosition().getCharacter();

    PrefixMapping prefixes = extractPrefixes(text);
    Node term = termAtPosition(text, line, col, prefixes);
    if (term == null) {
      return null;
    }

    String markdown = buildHoverMarkdown(term, index, prefixes);
    if (markdown == null || markdown.isBlank()) {
      return null;
    }

    return new Hover(new MarkupContent(MarkupKind.MARKDOWN, markdown));
  }

  /**
   * The schema index a document's IDE features (hover, completion, definition) should consult: the
   * {@link #effectiveEndpoint} schema when one applies and has resolved, otherwise the document's
   * workspace schema (nearest {@code opencgmes.jsonc}). Returns empty when no schema applies — no
   * config / config without schemas, or an endpoint not yet available (still loading, or the load
   * failed) — so the editor never shows information from the wrong (workspace) schema for an
   * endpoint document.
   */
  private Optional<SchemaIndex> documentSchemaIndex(String uri, String text) {
    return schemaManager
        .resolveSchema(effectiveEndpoints(uri, text), documentDir(uri))
        .map(rs -> rs.api().schemaIndex());
  }

  /**
   * The endpoint(s) a document's schema comes from — several file directives (or a glob pattern)
   * form a union of local files.
   *
   * <p>A {@code # [rdfarchitect=...]} directive wins over everything: it is the more specific
   * statement about where the <em>schema</em> comes from, while {@code endpoint} also says where
   * queries run. Otherwise the precedence mirrors the one the VS Code client uses to pick a cell's
   * <em>execution</em> target, so a cell validates against what it runs against:
   *
   * <ol>
   *   <li>the document's own {@code # [endpoint=...]} directives;
   *   <li>for notebook cells, the {@link NotebookDefaults notebook default} the client set;
   *   <li>for notebook cells, the {@code "cimnotebook"} connection marked {@code "default": true} —
   *       unless it declares {@code "schema": "workspace"}, which keeps the workspace schema.
   * </ol>
   *
   * <p>Returns an empty list when none applies — the document then uses its workspace schema. Only
   * cells consult the notebook fallbacks: a stand-alone {@code .rq}/{@code .ttl} file is not part
   * of a notebook and keeps its workspace schema.
   */
  private List<String> effectiveEndpoints(String uri, String text) {
    Optional<String> rdfArchitect = RdfArchitectDirective.parse(text);
    if (rdfArchitect.isPresent()) {
      return List.of(RdfArchitectDirective.SCHEME + rdfArchitect.get());
    }
    List<String> directives = EndpointDirective.parseAll(text);
    if (!directives.isEmpty() || !DocumentUris.isNotebookCell(uri)) {
      return directives;
    }
    String notebookDefault = notebookDefaults.forCell(uri);
    if (notebookDefault != null) {
      return List.of(notebookDefault);
    }
    NotebookConnection defaultConnection =
        NotebookConfigLoader.forDirectory(documentDir(uri)).config().defaultConnection();
    return defaultConnection != null
            && defaultConnection.url() != null
            && !defaultConnection.usesWorkspaceSchema()
        ? List.of(defaultConnection.url())
        : List.of();
  }

  // ---- Internal API ----------------------------------------------------------------------

  /** Called by {@link SchemaManager} after a successful schema load/reload. */
  void revalidateAll() {
    for (var entry : documents.entrySet()) {
      scheduleValidation(entry.getKey(), entry.getValue());
    }
  }

  void shutdown() {
    scheduler.shutdownNow();
    endpointPeek.shutdown();
  }

  // ---- Private ---------------------------------------------------------------------------

  private void scheduleValidation(String uri, String text) {
    cancelPending(uri);
    Kind kind = kinds.getOrDefault(uri, Kind.SPARQL);
    Runnable task =
        kind == Kind.SHACL ? () -> validateShacl(uri, text) : () -> validateSparql(uri, text);
    ScheduledFuture<?> future = scheduler.schedule(task, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
    pending.put(uri, future);
  }

  private void cancelPending(String uri) {
    ScheduledFuture<?> f = pending.remove(uri);
    if (f != null) {
      f.cancel(false);
    }
  }

  private void validateSparql(String uri, String text) {
    LanguageClient c = client.get();
    if (c == null) {
      return;
    }

    // A notebook cell may declare its schema source via "# [endpoint=...]" (or inherit one from the
    // notebook default / the default connection); otherwise the document's workspace schema
    // (nearest opencgmes.jsonc) is used. With neither, validation is syntax-only — there is no
    // bundled default schema.
    Path docDir = documentDir(uri);
    SchemaSource source = schemaManager.schemaSourceOf(effectiveEndpoints(uri, text), docDir);
    var schemaOpt = schemaManager.resolveFrom(source, docDir);
    if (schemaOpt.isEmpty()) {
      // No schema resolved: an endpoint that failed / is still loading, or no config + no
      // endpoint. Fall back to a schema-independent syntax check so broken SPARQL still gets
      // squiggles; flag the endpoint case as an error (the others are the normal no-config state).
      publishSyntaxOnly(uri, text, source != null);
      return;
    }

    ResolvedSchema schema = schemaOpt.get();
    try {
      var namedGraphScope = schema.namedGraphScope();
      SparqlValidationResult result =
          namedGraphScope.isEmpty()
              ? schema.api().validateSparql(text)
              : schema.api().validateSparql(text, namedGraphScope);
      var effective = schema.effective(result.annotations());
      var diagnostics = effective.stream().map(a -> convertSparqlAnnotation(a, text)).toList();
      publishDiagnostics(uri, diagnostics);
      LOG.debug("Validated {}: {} annotation(s)", uri, diagnostics.size());
    } catch (Exception e) {
      LOG.error("Error validating {}: {}", uri, e.getMessage(), e);
    }
  }

  /**
   * Publishes a schema-independent syntax check for a SPARQL document with no resolved schema — an
   * endpoint that is still loading or failed, or simply no config and no endpoint. Semantic checks
   * are skipped, but syntax errors are surfaced so the document never silently shows zero
   * diagnostics. When {@code endpointDeclared} is true a first-line error notice is added (the
   * endpoint could not be reached); for the plain no-config case no notice is shown.
   */
  private void publishSyntaxOnly(String uri, String text, boolean endpointDeclared) {
    try {
      var diagnostics = new ArrayList<Diagnostic>();
      if (endpointDeclared) {
        diagnostics.add(syntaxOnlyNotice(text));
      }
      SparqlValidationApi.checkSyntaxOnly(text)
          .annotations()
          .forEach(a -> diagnostics.add(convertSparqlAnnotation(a, text)));
      publishDiagnostics(uri, diagnostics);
    } catch (Exception e) {
      LOG.error("Error syntax-checking {}: {}", uri, e.getMessage(), e);
      publishDiagnostics(uri, List.of());
    }
  }

  /**
   * A first-line {@code ERROR} marking a document as syntax-only: its {@code # [endpoint=...]}
   * schema could not be resolved (still loading, or the endpoint failed — details are also shown as
   * a notification), so only syntax is checked and no schema-based validation is performed.
   */
  static Diagnostic syntaxOnlyNotice(String text) {
    int eol = text.indexOf('\n');
    int firstLineLen = (eol < 0) ? text.length() : eol;
    if (firstLineLen > 0 && text.charAt(firstLineLen - 1) == '\r') {
      firstLineLen--;
    }
    var range = new Range(new Position(0, 0), new Position(0, Math.max(1, firstLineLen)));
    return new Diagnostic(
        range,
        "Schema could not be loaded from the endpoint — only syntax is checked "
            + "(no schema-based validation).",
        DiagnosticSeverity.Error,
        "cimvocabcheck");
  }

  /**
   * Converts a standalone-SPARQL annotation to an LSP diagnostic.
   *
   * <p>Semantic errors (class/property references) keep their positions unchanged — they come from
   * {@link SourceLocator} and are reliable.
   *
   * <p>For syntax errors Jena's {@code getLine()}/{@code getColumn()} is unreliable (it can point
   * to the end of the preceding successfully-parsed token). The position depends on the message:
   *
   * <ul>
   *   <li><b>Errors in a parsed token</b> (message starts with {@code "Line N, column C:"}, e.g. an
   *       undeclared prefix): the message position is the start of the token and is used as is.
   *   <li><b>Lexical errors</b> (message starts with {@code "Lexical error at line N, column C"}):
   *       the message position IS reliable — Jena points one character past the bad token, so a
   *       backward scan finds the token start.
   *   <li><b>Parse errors</b> (message starts with {@code "Encountered …"}): Javacc error recovery
   *       can jump to an earlier valid position. The query is first scanned for a line that begins
   *       with an all-uppercase identifier not in the SPARQL keyword set — that identifier is the
   *       misspelled keyword. Without such a line, the message position is used.
   * </ul>
   *
   * <p>If no position is found, a zero-position fallback is used.
   */
  static Diagnostic convertSparqlAnnotation(SparqlValidationAnnotation a, String text) {
    if (a.term() != null) {
      int line = a.line() != null ? a.line() - 1 : 0;
      int col = a.column() != null ? a.column() - 1 : 0;
      var loc = new SourceLocator.Location(a.line(), a.column());
      int endCol = col + tokenLengthInSource(text, loc);
      return buildDiagnostic(
          a.severity(), a.message(), a.code(), line, col, Math.max(col + 1, endCol));
    }

    int line = 0;
    int col = 0;

    Matcher token = TOKEN_POSITION.matcher(Objects.toString(a.message(), ""));
    if (token.lookingAt()) {
      line = Integer.parseInt(token.group(1)) - 1;
      col = Integer.parseInt(token.group(2)) - 1;
    } else if (a.message() != null && a.message().startsWith("Lexical error")) {
      // Lexical error: message position is reliable. Column is one past the bad token.
      int[] pos = positionFromMessage(a.message(), text);
      if (pos != null) {
        line = pos[0];
        col = pos[1];
      }
    } else {
      // Parse error: message position is unreliable (Javacc error recovery).
      // Scan for a line starting with an unrecognised all-uppercase SPARQL keyword.
      int[] bad = findBadKeywordLine(text);
      if (bad != null) {
        line = bad[0];
        col = bad[1];
      } else {
        int[] pos = positionFromMessage(a.message(), text);
        if (pos != null) {
          line = pos[0];
          col = pos[1];
        }
      }
    }

    int endCol = col + tokenLengthInSource(text, new SourceLocator.Location(line + 1, col + 1));
    return buildDiagnostic(
        a.severity(), a.message(), a.code(), line, col, Math.max(col + 1, endCol));
  }

  /**
   * Scans the query text for the first line that starts with an all-uppercase identifier that is
   * NOT in {@link #SPARQL_STATEMENT_KEYWORDS}. Such an identifier is most likely a misspelled
   * SPARQL keyword (e.g. {@code CREEATE}, {@code INSEEERT}).
   *
   * @return {@code [lineIndex, colIndex]} (0-based) of the bad token, or {@code null}
   */
  static int[] findBadKeywordLine(String text) {
    if (text == null) {
      return null;
    }
    String[] lines = text.split("\n", -1);
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      String trimmed = line.stripLeading();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      // Lines not starting with a letter cannot be misspelled keywords.
      if (!Character.isLetter(trimmed.charAt(0))) {
        continue;
      }
      int tokenStart = line.length() - trimmed.length();
      int tokenEnd = tokenStart;
      while (tokenEnd < line.length() && Character.isLetter(line.charAt(tokenEnd))) {
        tokenEnd++;
      }
      String token = line.substring(tokenStart, tokenEnd);
      // Must be all-uppercase to look like a keyword (prefix names like "cim" are not).
      if (!token.equals(token.toUpperCase(Locale.ROOT))) {
        continue;
      }
      // Skip built-in function calls (e.g. COALESCE(), STR()) that follow a token boundary.
      if (tokenEnd < line.length() && line.charAt(tokenEnd) == '(') {
        continue;
      }
      if (!SPARQL_STATEMENT_KEYWORDS.contains(token)) {
        return new int[] {i, tokenStart};
      }
    }
    return null;
  }

  /** Scans backward from {@code col} (0-based) on the given line to find where the token starts. */
  private static int backScanToTokenStart(String text, int line, int col) {
    if (col <= 0 || text == null) {
      return Math.max(0, col);
    }
    String[] srcLines = text.split("\n", -1);
    if (line < 0 || line >= srcLines.length) {
      return col;
    }
    String src = srcLines[line];
    int end = Math.min(col, src.length());
    int start = end;
    while (start > 0 && !Character.isWhitespace(src.charAt(start - 1))) {
      start--;
    }
    return (start < end) ? start : col;
  }

  private static int[] positionFromMessage(String message, String text) {
    if (message == null) {
      return null;
    }
    Matcher m = SPARQL_POSITION.matcher(message);
    if (!m.find()) {
      return null;
    }
    int line = Integer.parseInt(m.group(1)) - 1;
    int col = backScanToTokenStart(text, line, Integer.parseInt(m.group(2)) - 1);
    return new int[] {line, col};
  }

  private void validateShacl(String uri, String text) {
    LanguageClient c = client.get();
    if (c == null) {
      return;
    }

    Path docDir = documentDir(uri);
    SchemaSource source = schemaManager.schemaSourceOf(effectiveEndpoints(uri, text), docDir);
    var schemaOpt = schemaManager.resolveFrom(source, docDir);
    if (schemaOpt.isEmpty()) {
      // No schema resolved: an endpoint that failed / is still loading, or no config + no
      // endpoint. Fall back to a schema-independent check (Turtle parse, embedded-SPARQL
      // syntax, vocabulary typos); flag the endpoint case as an error.
      publishShaclSyntaxOnly(uri, text, source != null);
      return;
    }
    ResolvedSchema schema = schemaOpt.get();

    // Parse Turtle. On failure, collect the parse error and attempt recovery so that
    // CIMVocabCheck schema errors are still shown alongside the syntax problem.
    ParsedTurtle parsed = parseTurtle(text);
    Model model = parsed.model();
    var diagnostics = new ArrayList<>(parsed.parseErrors());

    try {
      ShaclValidationResult result = schema.api().validateShacl(model.getGraph());

      // Shape-structure annotations: apply the severity policy, then locate in Turtle source.
      for (var a : schema.effective(result.shapeAnnotations())) {
        diagnostics.add(convertShapeAnnotation(a, text, model));
      }

      // Embedded-SPARQL annotations: apply the severity policy per embedded result.
      for (var er : result.embeddedResults()) {
        String kind = er.embedded().kind().toString();
        for (var a : schema.effective(er.result().annotations())) {
          diagnostics.add(convertEmbeddedAnnotation(a, kind, er.embedded(), text));
        }
      }

      publishDiagnostics(uri, diagnostics);
      LOG.debug("Validated SHACL {}: {} diagnostic(s)", uri, diagnostics.size());
    } catch (Exception e) {
      LOG.error("Error validating SHACL {}: {}", uri, e.getMessage(), e);
      publishDiagnostics(uri, diagnostics); // still publish any parse errors
    }
  }

  /**
   * Publishes a schema-independent syntax check for a SHACL/Turtle document whose schema could not
   * be resolved (endpoint still loading or failed). Reports Turtle parse errors and the syntax of
   * any embedded SPARQL fragments, but skips all schema-dependent semantic checks, so the document
   * never silently shows zero diagnostics. The SHACL analogue of {@link #publishSyntaxOnly}.
   */
  private void publishShaclSyntaxOnly(String uri, String text, boolean endpointDeclared) {
    try {
      ParsedTurtle parsed = parseTurtle(text);
      var diagnostics = new ArrayList<>(parsed.parseErrors());
      if (endpointDeclared) {
        diagnostics.add(syntaxOnlyNotice(text));
      }
      boolean checkStdVocab = schemaManager.checkStandardVocabularyFor(documentDir(uri));
      ShaclValidationResult result =
          SparqlValidationApi.checkShaclSyntaxOnly(parsed.model().getGraph(), checkStdVocab);
      // Schema-independent shape findings (vocabulary typos such as sh:taaargetClass).
      for (var a : result.shapeAnnotations()) {
        diagnostics.add(convertShapeAnnotation(a, text, parsed.model()));
      }
      for (var er : result.embeddedResults()) {
        String kind = er.embedded().kind().toString();
        for (var a : er.result().annotations()) {
          diagnostics.add(convertEmbeddedAnnotation(a, kind, er.embedded(), text));
        }
      }
      publishDiagnostics(uri, diagnostics);
    } catch (Exception e) {
      LOG.error("Error syntax-checking SHACL {}: {}", uri, e.getMessage(), e);
      publishDiagnostics(uri, List.of());
    }
  }

  /** A parsed Turtle model paired with any parse-error diagnostics collected while parsing it. */
  private record ParsedTurtle(Model model, List<Diagnostic> parseErrors) {}

  /**
   * Parses {@code text} as Turtle, recovering from an unrecognised {@code @keyword} directive so
   * that as much of the file as possible is still loaded into the returned model. Any parse error
   * is returned as a diagnostic rather than thrown, so callers can surface it alongside (or instead
   * of) semantic diagnostics.
   */
  private static ParsedTurtle parseTurtle(String text) {
    var parseErrors = new ArrayList<Diagnostic>();
    Model model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(text, Lang.TURTLE).parse(model);
    } catch (Exception e) {
      parseErrors.add(turtleParseErrorDiagnostic(e, text));
      // Recovery: replace unrecognised @keyword directives with @prefix so Jena can parse the
      // rest of the file and downstream (schema or embedded-SPARQL) errors still appear.
      String recovered = fixWrongTurtleDirectives(text);
      if (!recovered.equals(text)) {
        model = ModelFactory.createDefaultModel();
        try {
          RDFParser.fromString(recovered, Lang.TURTLE).parse(model);
        } catch (Exception ignored) {
          /* recovery also failed; model stays empty */
        }
      }
    }
    return new ParsedTurtle(model, parseErrors);
  }

  static Diagnostic convertShapeAnnotation(
      SparqlValidationAnnotation a, String text, PrefixMapping prefixes) {
    var loc = SourceLocator.locateWithHint(text, a.term(), prefixes, a.locationHint());
    int line = loc.line() != null ? loc.line() - 1 : 0;
    int col = loc.column() != null ? loc.column() - 1 : 0;
    int endCol = col + tokenLengthInSource(text, loc);
    return buildDiagnostic(a.severity(), a.message(), a.code(), line, col, endCol);
  }

  /**
   * Returns the character length of the SPARQL/Turtle token that starts at {@code loc}.
   *
   * <p>Handles three token forms: {@code <full-IRI>} (scan to {@code >}), {@code prefix:local} and
   * keywords (scan to first delimiter), and falls back to 1.
   */
  private static int tokenLengthInSource(String text, SourceLocator.Location loc) {
    if (loc.line() == null || loc.column() == null || text == null) {
      return 1;
    }
    String[] lines = text.split("\n", -1);
    int li = loc.line() - 1;
    if (li < 0 || li >= lines.length) {
      return 1;
    }
    String src = lines[li];
    int ci = loc.column() - 1;
    if (ci < 0 || ci >= src.length()) {
      return 1;
    }
    if (src.charAt(ci) == '<') {
      int close = src.indexOf('>', ci);
      return close >= 0 ? close - ci + 1 : 1;
    }
    int end = ci;
    while (end < src.length()) {
      char c = src.charAt(end);
      if (Character.isWhitespace(c)
          || c == ';'
          || c == ','
          || c == '('
          || c == ')'
          || c == '['
          || c == ']'
          || c == '{'
          || c == '}'
          || c == '#') {
        break;
      }
      end++;
    }
    return Math.max(1, end - ci);
  }

  private static final Pattern JENA_POSITION =
      Pattern.compile("\\[line:\\s*(\\d+),\\s*col:\\s*(\\d+)\\s*\\]");

  /** Matches Jena's human-readable SPARQL error position: "at line N, column C". */
  private static final Pattern SPARQL_POSITION = Pattern.compile("line (\\d+), column (\\d+)");

  /** Matches the message prefix Jena uses when it knows the start of the wrong token. */
  private static final Pattern TOKEN_POSITION = Pattern.compile("Line (\\d+), column (\\d+):");

  /**
   * SPARQL / SPARQL-Update keywords that can legitimately appear as the first token on a line. Used
   * to distinguish a valid keyword from a misspelled one when locating parse errors.
   */
  static final Set<String> SPARQL_STATEMENT_KEYWORDS =
      Set.of(
          // Query forms
          "SELECT",
          "CONSTRUCT",
          "ASK",
          "DESCRIBE",
          // Update operations
          "INSERT",
          "DELETE",
          "LOAD",
          "CLEAR",
          "DROP",
          "ADD",
          "MOVE",
          "COPY",
          "CREATE",
          // Clauses that routinely start a line
          "WHERE",
          "OPTIONAL",
          "FILTER",
          "UNION",
          "GRAPH",
          "MINUS",
          "SERVICE",
          "BIND",
          "VALUES",
          "LIMIT",
          "OFFSET",
          "ORDER",
          "GROUP",
          "HAVING",
          "WITH",
          "FROM",
          "NAMED",
          "USING",
          "SILENT",
          "ALL",
          "DEFAULT",
          "INTO",
          "DATA",
          "NOT",
          "EXISTS",
          "DISTINCT",
          "REDUCED",
          "AS",
          "BY",
          "IN",
          "TO",
          // Declarations
          "PREFIX",
          "BASE");

  /**
   * Builds a diagnostic for a Jena Turtle parse error.
   *
   * <p>Extracts the position from the Jena exception message and extends the highlighted range to
   * cover the full token at that position (not just the single character that Jena points at, which
   * would be just the {@code @} for a directive like {@code @prfx}).
   */
  private static Diagnostic turtleParseErrorDiagnostic(Exception e, String text) {
    int line = 0;
    int col = 0;
    String msg = e.getMessage();
    if (msg != null) {
      Matcher m = JENA_POSITION.matcher(msg);
      if (m.find()) {
        line = Math.max(0, Integer.parseInt(m.group(1)) - 1);
        col = Math.max(0, Integer.parseInt(m.group(2)) - 1);
      }
    }
    int endCol = col + tokenLengthInSource(text, new SourceLocator.Location(line + 1, col + 1));
    String display = msg != null ? msg : e.getClass().getSimpleName();
    return new Diagnostic(
        new Range(new Position(line, col), new Position(line, endCol)),
        "Turtle/SHACL parse error: " + display,
        DiagnosticSeverity.Error,
        "cimvocabcheck");
  }

  static Diagnostic convertEmbeddedAnnotation(
      SparqlValidationAnnotation a, String kind, EmbeddedSparql embedded, String turtleText) {
    String msg = "[embedded " + kind + "] " + a.message();

    // Map the rendered-query position back into the Turtle source. EmbeddedSourceMapper also
    // re-parses the "line N, column C" position from the message for syntax errors, where Jena's
    // reported line/column can point at the wrong token.
    int[] pos = EmbeddedSourceMapper.toTurtlePosition(a, embedded, turtleText);
    int line = pos[0];
    int col = pos[1];

    // Unless the message names the token start, Jena's column points to the character AFTER the
    // bad token (e.g. the space that follows the misspelled keyword). Scan backwards to find the
    // token start.
    if (a.term() == null
        && !TOKEN_POSITION.matcher(Objects.toString(a.message(), "")).lookingAt()) {
      col = backScanToTokenStart(turtleText, line, col);
    }

    int endCol =
        col + tokenLengthInSource(turtleText, new SourceLocator.Location(line + 1, col + 1));
    return buildDiagnostic(a.severity(), msg, a.code(), line, col, Math.max(col + 1, endCol));
  }

  /**
   * Replaces unrecognised {@code @keyword} Turtle directives (e.g. {@code @prfx}) with
   * {@code @prefix} so that a file with a directive typo can still be partially parsed. Only lines
   * outside {@code """..."""} blocks are touched.
   */
  private static String fixWrongTurtleDirectives(String text) {
    String[] lines = text.split("\n", -1);
    StringBuilder sb = new StringBuilder();
    boolean inTripleQuote = false;
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      // Track whether we are inside a """ ... """ block.
      int tripleCount = 0;
      int idx = 0;
      while ((idx = line.indexOf("\"\"\"", idx)) >= 0) {
        tripleCount++;
        idx += 3;
      }
      if (!inTripleQuote) {
        String trimmed = line.stripLeading();
        if (trimmed.startsWith("@")
            && !trimmed.startsWith("@prefix")
            && !trimmed.startsWith("@base")) {
          // Replace the @wrongKeyword with @prefix; leave the rest untouched.
          line = line.replaceFirst("@[A-Za-z]+", "@prefix");
        }
        if (tripleCount % 2 != 0) {
          inTripleQuote = true;
        }
      } else {
        if (tripleCount % 2 != 0) {
          inTripleQuote = false;
        }
      }
      sb.append(line);
      if (i < lines.length - 1) {
        sb.append('\n');
      }
    }
    return sb.toString();
  }

  private static Diagnostic buildDiagnostic(
      SparqlValidationSeverity severity,
      String message,
      SparqlValidationCode code,
      int line,
      int col,
      int endCol) {
    DiagnosticSeverity lspSeverity =
        switch (severity) {
          case ERROR -> DiagnosticSeverity.Error;
          case WARN -> DiagnosticSeverity.Warning;
          case INFO -> DiagnosticSeverity.Information;
        };
    Diagnostic d =
        new Diagnostic(
            new Range(new Position(line, col), new Position(line, endCol)),
            message,
            lspSeverity,
            "cimvocabcheck");
    d.setCode(Either.forLeft(code.name()));
    return d;
  }

  private void publishDiagnostics(String uri, List<Diagnostic> diagnostics) {
    LanguageClient c = client.get();
    if (c != null) {
      c.publishDiagnostics(new PublishDiagnosticsParams(uri, diagnostics));
    }
  }

  /**
   * Classifies a document as SPARQL or SHACL, or {@code null} when it is not a document this server
   * validates.
   *
   * <p>File-extension detection runs first so the file-based path (and the IntelliJ client, which
   * opens real files) is unaffected. languageId detection then catches documents without a
   * recognised extension — notably SPARQL Notebook cells, which arrive under the {@code
   * vscode-notebook-cell} scheme with a bare cell URI.
   */
  static Kind classify(String uri, String languageId) {
    if (isTurtleFile(uri)) {
      return Kind.SHACL;
    }
    if (isSparqlFile(uri)) {
      return Kind.SPARQL;
    }
    if (languageId != null) {
      String id = languageId.toLowerCase(Locale.ROOT);
      if (id.equals("shacl") || id.equals("turtle")) {
        return Kind.SHACL;
      }
      if (id.equals("sparql")) {
        return Kind.SPARQL;
      }
    }
    return null;
  }

  /**
   * Best-effort parent directory of a document URI, used for config discovery and to resolve
   * relative endpoint paths. Notebook cells resolve against the notebook file's directory — see
   * {@link DocumentUris}.
   */
  static Path documentDir(String uri) {
    return DocumentUris.dir(uri);
  }

  private static boolean isSparqlFile(String uri) {
    String lower = uri.toLowerCase(Locale.ROOT);
    return lower.endsWith(".rq") || lower.endsWith(".sparql");
  }

  private static boolean isTurtleFile(String uri) {
    String lower = uri.toLowerCase(Locale.ROOT);
    return lower.endsWith(".ttl") || lower.endsWith(".shacl");
  }

  // ---- Completion helpers ----------------------------------------------------------------

  /**
   * Builds completion items for the token being typed at {@code (line, col)} in {@code text}.
   *
   * <p>Completions are only returned when the cursor is inside a {@code prefix:local} token whose
   * namespace prefix is declared in the document. This avoids flooding the list on unqualified
   * input. Context detection (class vs. property position) narrows the kind of items returned when
   * the cursor follows a type-like predicate.
   */
  static List<CompletionItem> buildCompletionItems(
      String text, int line, int col, SchemaIndex index) {
    if (text == null || index == null) {
      return List.of();
    }
    String[] lines = text.split("\n", -1);
    if (line < 0 || line >= lines.length) {
      return List.of();
    }
    String src = lines[line];

    int safeCol = Math.min(col, src.length());
    if (safeCol > 0 && isInLineComment(src, safeCol - 1)) {
      return List.of();
    }

    PrefixMapping prefixes = extractPrefixes(text);

    // Find the start of the token being typed.
    int tokenStart = safeCol;
    while (tokenStart > 0 && isNameChar(src.charAt(tokenStart - 1))) {
      tokenStart--;
    }
    String typedSoFar = src.substring(tokenStart, safeCol);

    // Only complete when a recognized prefix has been typed (e.g. "cim:").
    int colonIdx = typedSoFar.indexOf(':');
    if (colonIdx <= 0) {
      return List.of();
    }
    String pfx = typedSoFar.substring(0, colonIdx);
    String localFilter = typedSoFar.substring(colonIdx + 1).toLowerCase(Locale.ROOT);
    String ns = prefixes.getNsPrefixURI(pfx);
    if (ns == null) {
      return List.of();
    }

    boolean classCtx = isClassContext(src, tokenStart, prefixes);
    Range replaceRange = new Range(new Position(line, tokenStart), new Position(line, safeCol));
    List<VersionIri> allProfiles = index.getAllProfiles();
    var items = new ArrayList<CompletionItem>();

    // In class context only show classes; otherwise show both classes and properties.
    for (Node cls : index.allClasses()) {
      addIfMatching(
          cls,
          ns,
          pfx,
          localFilter,
          replaceRange,
          CompletionItemKind.Class,
          index,
          allProfiles,
          items);
    }
    if (!classCtx) {
      for (Node prop : index.allProperties()) {
        addIfMatching(
            prop,
            ns,
            pfx,
            localFilter,
            replaceRange,
            CompletionItemKind.Property,
            index,
            allProfiles,
            items);
      }
    }

    // Standard vocabulary terms (rdf/rdfs/owl/sh) when the typed prefix resolves to a closed
    // standard namespace — e.g. sh:minCount, sh:NodeShape, owl:Class, rdf:type, rdfs:label.
    if (StandardVocabulary.isClosedNamespaceUri(ns)) {
      for (Node cls : StandardVocabulary.classNodes()) {
        addIfMatching(
            cls,
            ns,
            pfx,
            localFilter,
            replaceRange,
            CompletionItemKind.Class,
            index,
            allProfiles,
            items);
      }
      if (!classCtx) {
        for (Node prop : StandardVocabulary.propertyNodes()) {
          addIfMatching(
              prop,
              ns,
              pfx,
              localFilter,
              replaceRange,
              CompletionItemKind.Property,
              index,
              allProfiles,
              items);
        }
      }
    }

    // Object position after an enum-ranged property: offer that enumeration's members, e.g.
    // after `cim:WindGeneratingUnit.windGenUnitType ` offer cim:WindGenUnitKind.offshore/.onshore.
    // The governing property can be several lines above the cursor (long CIM property names are
    // routinely wrapped onto their own line) or not textually adjacent at all (a SHACL `sh:in ( )`
    // list, where the property is instead named by `sh:path` earlier in the enclosing shape) —
    // governingPredicate handles both by scanning the whole document, not just the current line.
    if (!classCtx) {
      int offset = toOffset(lines, line, tokenStart);
      Node predicate = governingPredicate(text, offset, prefixes, index, allProfiles);
      if (predicate != null) {
        for (Node range : index.rangesOf(predicate, allProfiles)) {
          for (Node member : index.enumMembersOf(range, allProfiles)) {
            addIfMatching(
                member,
                ns,
                pfx,
                localFilter,
                replaceRange,
                CompletionItemKind.EnumMember,
                index,
                allProfiles,
                items);
          }
        }
      }
    }

    items.sort(Comparator.comparing(CompletionItem::getLabel));
    return items;
  }

  /**
   * Returns the absolute character offset of {@code (line, col)} within the joined {@code lines}.
   */
  private static int toOffset(String[] lines, int line, int col) {
    int offset = 0;
    for (int i = 0; i < line; i++) {
      offset += lines[i].length() + 1; // +1 for the '\n' consumed by split
    }
    return offset + col;
  }

  /**
   * {@code sh:path} followed by a {@code prefix:local} token — used to find the property that
   * governs a SHACL {@code sh:in ( … )} / {@code sh:hasValue} value, which is not textually
   * adjacent to the value at all.
   */
  private static final Pattern SH_PATH_PATTERN =
      Pattern.compile("sh:path\\s+([\\w.\\-]+:[\\w.\\-]+)");

  /**
   * Resolves the property that governs the value being typed at {@code offset}, for enum-member
   * completion. Two forms are recognised:
   *
   * <ol>
   *   <li>The value directly follows its property, e.g. {@code
   *       cim:WindGeneratingUnit.windGenUnitType cim:Wind} — the common SPARQL/Turtle triple form.
   *       {@code previousToken} already skips whitespace (including newlines), so the property may
   *       be on an earlier line (long CIM property names are routinely wrapped onto their own
   *       line).
   *   <li>The value is an item of a SHACL {@code sh:in ( … )} list or a {@code sh:hasValue}, where
   *       the governing property is instead named by {@code sh:path} earlier in the enclosing
   *       shape. The nearest {@code sh:path} before {@code offset} is used.
   * </ol>
   */
  private static Node governingPredicate(
      String text, int offset, PrefixMapping prefixes, SchemaIndex index, List<VersionIri> scope) {
    String prev = previousToken(text, offset);
    Node adjacent = resolvePrefixedName(prev, prefixes);
    if (adjacent != null && !index.rangesOf(adjacent, scope).isEmpty()) {
      return adjacent;
    }
    String before = text.substring(0, Math.min(offset, text.length()));
    Matcher m = SH_PATH_PATTERN.matcher(before);
    String lastPath = null;
    while (m.find()) {
      lastPath = m.group(1);
    }
    return lastPath == null ? null : resolvePrefixedName(lastPath, prefixes);
  }

  /**
   * Resolves a {@code prefix:local} token to a URI node using {@code prefixes}, or {@code null}
   * when it isn't prefixed or its prefix is undeclared.
   */
  private static Node resolvePrefixedName(String token, PrefixMapping prefixes) {
    if (token == null || token.isEmpty()) {
      return null;
    }
    int colon = token.indexOf(':');
    if (colon <= 0) {
      return null;
    }
    String ns = prefixes.getNsPrefixURI(token.substring(0, colon));
    if (ns == null) {
      return null;
    }
    return NodeFactory.createURI(ns + token.substring(colon + 1));
  }

  private static void addIfMatching(
      Node term,
      String ns,
      String pfx,
      String localFilter,
      Range replaceRange,
      CompletionItemKind kind,
      SchemaIndex index,
      List<VersionIri> allProfiles,
      List<CompletionItem> out) {
    if (!term.isURI() || !term.getURI().startsWith(ns)) {
      return;
    }
    String local = term.getURI().substring(ns.length());
    if (local.isEmpty() || !local.toLowerCase(Locale.ROOT).startsWith(localFilter)) {
      return;
    }

    String abbrev = pfx + ":" + local;
    CompletionItem item = new CompletionItem(abbrev);
    item.setKind(kind);
    item.setTextEdit(Either.forLeft(new TextEdit(replaceRange, abbrev)));
    index
        .labelOf(term, allProfiles)
        .ifPresent(
            label -> {
              if (!label.equals(local)) {
                item.setDetail(label);
              }
            });
    index
        .commentOf(term, allProfiles)
        .ifPresent(
            comment -> item.setDocumentation(new MarkupContent(MarkupKind.MARKDOWN, comment)));
    out.add(item);
  }

  /** IRIs whose object position is a class reference. */
  private static final Set<String> CLASS_POSITION_IRIS =
      Set.of(
          "http://www.w3.org/1999/02/22-rdf-syntax-ns#type",
          "http://www.w3.org/ns/shacl#targetClass",
          "http://www.w3.org/ns/shacl#class",
          "http://www.w3.org/2000/01/rdf-schema#subClassOf",
          "http://www.w3.org/ns/shacl#datatype");

  /**
   * Returns {@code true} when the cursor is in object position after a type-like predicate (e.g.
   * {@code a}, {@code rdf:type}, {@code sh:targetClass}).
   *
   * <p>Scans backward from {@code tokenStart} past whitespace to find the preceding token and
   * checks it against the known set of type predicates.
   */
  static boolean isClassContext(String src, int tokenStart, PrefixMapping prefixes) {
    String prev = previousToken(src, tokenStart);
    if (prev.isEmpty()) {
      return false;
    }
    if ("a".equals(prev)) {
      return true;
    }
    int colon = prev.indexOf(':');
    if (colon > 0) {
      String ns = prefixes.getNsPrefixURI(prev.substring(0, colon));
      if (ns != null) {
        return CLASS_POSITION_IRIS.contains(ns + prev.substring(colon + 1));
      }
    }
    return false;
  }

  /**
   * Returns the whitespace-delimited token immediately preceding {@code tokenStart} (skipping
   * intervening whitespace), or {@code ""} when there is none. Token characters are {@link
   * #isNameChar}, so {@code cim:WindGeneratingUnit.windGenUnitType} is returned whole.
   */
  private static String previousToken(String src, int tokenStart) {
    int i = tokenStart - 1;
    while (i >= 0 && Character.isWhitespace(src.charAt(i))) {
      i--;
    }
    if (i < 0) {
      return "";
    }
    int end = i + 1;
    while (i >= 0 && isNameChar(src.charAt(i))) {
      i--;
    }
    return src.substring(i + 1, end);
  }

  /**
   * Resolves the {@code prefix:local} predicate token immediately preceding {@code tokenStart} to a
   * URI node, or {@code null} when the preceding token is absent, not prefixed, or uses an
   * undeclared prefix. Used to offer an enumeration's members in object position.
   */
  static Node precedingPredicate(String src, int tokenStart, PrefixMapping prefixes) {
    return resolvePrefixedName(previousToken(src, tokenStart), prefixes);
  }

  // ---- Hover helpers ---------------------------------------------------------------------

  /** Extracts all PREFIX / @prefix declarations from raw text (handles invalid documents). */
  private static PrefixMapping extractPrefixes(String text) {
    PrefixMapping pm = PrefixMapping.Factory.create();
    DefaultPrefixes.declaredPrefixes(text)
        .forEach(
            (name, ns) -> {
              try {
                pm.setNsPrefix(name, ns);
              } catch (Exception ignored) {
                // Intentionally ignored.
              }
            });
    return pm;
  }

  /**
   * Returns the schema term (URI node) under the cursor, or {@code null} if none.
   *
   * <p>Tries, in order: {@code <full IRI>}, {@code prefix:local} name, and the {@code a} keyword
   * (resolved to {@code rdf:type}).
   */
  static Node termAtPosition(String text, int line0, int col0, PrefixMapping prefixes) {
    if (text == null) {
      return null;
    }
    String[] lines = text.split("\n", -1);
    if (line0 < 0 || line0 >= lines.length) {
      return null;
    }
    return termInLine(lines[line0], col0, prefixes);
  }

  /**
   * The same resolution against a line that has already been split out of the document.
   *
   * <p>Scanning a whole document for its terms resolves one token after another, and splitting the
   * text again for each of them would make that scan quadratic in the document size.
   */
  private static Node termInLine(String src, int col0, PrefixMapping prefixes) {
    if (src.isEmpty() || col0 < 0) {
      return null;
    }
    int col = Math.min(col0, src.length() - 1);

    // Skip positions inside a # comment
    if (isInLineComment(src, col)) {
      return null;
    }

    // 1. Try <full IRI>
    {
      int lt = -1;
      int gt = -1;
      if (src.charAt(col) == '>') {
        // Cursor is on the closing '>': scan left for the matching '<'
        gt = col;
        for (int i = col - 1; i >= 0; i--) {
          char c = src.charAt(i);
          if (c == '<') {
            lt = i;
            break;
          }
          if (Character.isWhitespace(c) || c == '>') {
            break;
          }
        }
      } else {
        // Scan left for '<', stopping at '>' or whitespace (cursor inside or at '<')
        for (int i = col; i >= 0; i--) {
          char c = src.charAt(i);
          if (c == '<') {
            lt = i;
            break;
          }
          if (Character.isWhitespace(c) || c == '>') {
            break;
          }
        }
        if (lt >= 0) {
          int g = src.indexOf('>', lt + 1);
          if (g > lt && col <= g) {
            gt = g;
          }
        }
      }
      if (lt >= 0 && gt > lt) {
        String iri = src.substring(lt + 1, gt);
        if (!iri.isEmpty() && iri.contains(":")) {
          return NodeFactory.createURI(iri);
        }
      }
    }

    // 2. Extract prefixed-name token (letters, digits, '.', '-', '_', ':', '%')
    if (!isNameChar(src.charAt(col))) {
      return null;
    }
    int start = col;
    while (start > 0 && isNameChar(src.charAt(start - 1))) {
      start--;
    }
    int end = col + 1;
    while (end < src.length() && isNameChar(src.charAt(end))) {
      end++;
    }
    String token = src.substring(start, end);
    if (token.isEmpty()) {
      return null;
    }

    // 'a' keyword → rdf:type (only if preceded by non-name char to avoid matching "name")
    if ("a".equals(token)) {
      return RDF.type.asNode();
    }

    int colon = token.indexOf(':');
    if (colon <= 0) {
      return null;
    }
    // Reject tokens with a second colon (e.g. http:// would appear as full IRI, not here)
    if (token.indexOf(':', colon + 1) >= 0) {
      return null;
    }
    String pfx = token.substring(0, colon);
    String local = token.substring(colon + 1);
    if (local.isEmpty()) {
      return null;
    }
    String ns = prefixes.getNsPrefixURI(pfx);
    if (ns == null) {
      return null;
    }
    return NodeFactory.createURI(ns + local);
  }

  private static boolean isNameChar(char c) {
    return Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '_' || c == ':' || c == '%';
  }

  private static boolean isInLineComment(String src, int col) {
    boolean inSingle = false;
    boolean inDouble = false;
    boolean inIri = false;
    for (int i = 0; i < col && i < src.length(); i++) {
      char c = src.charAt(i);
      if (c == '\\' && (inSingle || inDouble)) {
        i++;
        continue;
      }
      if (inIri) {
        if (c == '>') {
          inIri = false;
        }
      } else if (c == '<' && !inSingle && !inDouble) {
        inIri = true;
      } else if (c == '\'' && !inDouble) {
        inSingle = !inSingle;
      } else if (c == '"' && !inSingle) {
        inDouble = !inDouble;
      } else if (c == '#' && !inSingle && !inDouble) {
        return true;
      }
    }
    return false;
  }

  /**
   * Builds a Markdown hover string for the given term, or returns {@code null} if the term is not
   * found in the schema.
   */
  private static String buildHoverMarkdown(
      Node term, SchemaIndex index, PrefixMapping docPrefixes) {
    if (!term.isURI()) {
      return null;
    }

    boolean isProperty = !index.findProperty(term).isEmpty();
    boolean isClass = !index.findClass(term).isEmpty();
    boolean isEnumMember = !isProperty && !isClass && !index.findEnumMember(term).isEmpty();
    if (!isProperty && !isClass && !isEnumMember) {
      return null;
    }

    List<VersionIri> termProfiles =
        isProperty
            ? index.findProperty(term)
            : isClass ? index.findClass(term) : index.findEnumMember(term);

    var sb = new StringBuilder();

    // --- Header: abbreviated IRI in bold + label if distinct ---
    String abbrev = abbreviateUri(term.getURI(), docPrefixes);
    sb.append("**`").append(abbrev).append("`**");
    index
        .labelOf(term, termProfiles)
        .ifPresent(
            l -> {
              // Only append if label adds information beyond the local name
              String localName = localName(term.getURI());
              if (!l.equals(localName) && !l.equals(abbrev)) {
                sb.append(" — ").append(l);
              }
            });
    sb.append("\n\n");

    // --- rdfs:comment ---
    index.commentOf(term, termProfiles).ifPresent(c -> sb.append(c).append("\n\n"));

    // --- Domain / Range / Profile table ---
    Set<Node> domains = isProperty ? index.domainsOf(term, termProfiles) : Set.of();
    Set<Node> ranges = isProperty ? index.rangesOf(term, termProfiles) : Set.of();

    sb.append("| | |\n|---|---|\n");
    if (!domains.isEmpty()) {
      sb.append("| **Domain** | ");
      domains.stream()
          .filter(Node::isURI)
          .map(n -> "`" + abbreviateUri(n.getURI(), docPrefixes) + "`")
          .sorted()
          .forEach(s -> sb.append(s).append(' '));
      sb.append("|\n");
    }
    if (!ranges.isEmpty()) {
      sb.append("| **Range** | ");
      ranges.stream()
          .filter(Node::isURI)
          .map(n -> "`" + abbreviateUri(n.getURI(), docPrefixes) + "`")
          .sorted()
          .forEach(s -> sb.append(s).append(' '));
      sb.append("|\n");
    }
    sb.append("| **Profile** | ");
    termProfiles.stream()
        .map(v -> "`" + shortProfileIri(v.iri()) + "`")
        .forEach(p -> sb.append(p).append(' '));
    sb.append("|\n");

    return sb.toString().trim();
  }

  private static String abbreviateUri(String iri, PrefixMapping pm) {
    String best = null;
    int bestNsLen = 0;
    for (var e : pm.getNsPrefixMap().entrySet()) {
      String ns = e.getValue();
      if (ns != null && iri.startsWith(ns) && ns.length() > bestNsLen) {
        String local = iri.substring(ns.length());
        if (!local.isEmpty()) {
          best = e.getKey() + ":" + local;
          bestNsLen = ns.length();
        }
      }
    }
    return best != null ? best : "<" + iri + ">";
  }

  private static String localName(String iri) {
    int last = Math.max(iri.lastIndexOf('/'), iri.lastIndexOf('#'));
    return last >= 0 ? iri.substring(last + 1) : iri;
  }

  private static String shortProfileIri(String iri) {
    int last = iri.lastIndexOf('/');
    if (last < 0) {
      return iri;
    }
    int prev = iri.lastIndexOf('/', last - 1);
    return prev >= 0 ? iri.substring(prev + 1) : iri.substring(last + 1);
  }
}
