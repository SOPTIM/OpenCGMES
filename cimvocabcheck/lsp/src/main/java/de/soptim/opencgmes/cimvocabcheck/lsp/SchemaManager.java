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

import de.soptim.opencgmes.cimvocabcheck.core.CgmesSchemaLoader;
import de.soptim.opencgmes.cimvocabcheck.core.DefaultPrefixes;
import de.soptim.opencgmes.cimvocabcheck.core.RuleSeverities;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationApi;
import de.soptim.opencgmes.cimvocabcheck.core.StrictnessLevel;
import de.soptim.opencgmes.cimvocabcheck.core.VersionIri;
import de.soptim.opencgmes.cimvocabcheck.core.config.CimvocabcheckConfig;
import de.soptim.opencgmes.cimvocabcheck.core.config.ConfigLoader;
import de.soptim.opencgmes.cimvocabcheck.core.schema.EndpointSchema;
import de.soptim.opencgmes.cimvocabcheck.core.schema.EndpointSchemaLoader;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfArchitectSchemaLoader;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfArchitectSource;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfsSchemaIndex;
import de.soptim.opencgmes.cimvocabcheck.lsp.notebook.FileGlobs;
import de.soptim.opencgmes.cimvocabcheck.lsp.notebook.NotebookConfigLoader;
import de.soptim.opencgmes.cimvocabcheck.lsp.notebook.NotebookConnection;
import de.soptim.opencgmes.cimvocabcheck.lsp.schema.SchemaLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import org.apache.jena.graph.Node;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.MessageType;
import org.eclipse.lsp4j.services.LanguageClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages schema loading on a background thread.
 *
 * <p>Callers register {@code onLoaded} callbacks that fire each time a schema load (or reload)
 * succeeds — typically to re-trigger validation on all open documents.
 */
final class SchemaManager {

  private static final Logger LOG = LoggerFactory.getLogger(SchemaManager.class);

  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "schema-loader");
            t.setDaemon(true);
            return t;
          });

  /**
   * Separate pool for remote endpoint fetches. A remote load is a SELECT plus a CONSTRUCT per
   * profile graph, each with a {@link #REMOTE_TIMEOUT} timeout, so a slow or unreachable endpoint
   * can take a long time. Keeping it off the single {@link #executor} ensures a config reload
   * (opencgmes.jsonc edit) and other endpoint loads stay responsive instead of queueing behind it.
   */
  private final ExecutorService endpointExecutor =
      Executors.newFixedThreadPool(
          4,
          new ThreadFactory() {
            private final AtomicInteger threadNum = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
              Thread t = new Thread(r, "schema-endpoint-loader-" + threadNum.getAndIncrement());
              t.setDaemon(true);
              return t;
            }
          });

  /**
   * The <em>primary</em> workspace schema — the one discovered from the workspace root, or {@code
   * null} when no config (or a config without schemas) is found. It backs the workspace-global
   * operations that have no document context (workspace symbols, the explain command) and the
   * endpoint-schema builds.
   */
  private final AtomicReference<SparqlValidationApi> apiRef = new AtomicReference<>();

  private final AtomicReference<StrictnessLevel> levelRef =
      new AtomicReference<>(StrictnessLevel.DEFAULT);
  private final AtomicReference<RuleSeverities> rulesRef =
      new AtomicReference<>(RuleSeverities.NONE);
  private final AtomicReference<DefinitionIndex> defRef = new AtomicReference<>();
  private final AtomicReference<Map<Node, Collection<VersionIri>>> namedGraphRef =
      new AtomicReference<>(Map.of());

  /** Whether the primary workspace schema was read from RDFArchitect, through the connection. */
  private volatile boolean primaryFromRdfArchitect;

  /** Profile → schema graph of the primary workspace schema; empty for a file-backed one. */
  private final AtomicReference<Map<VersionIri, String>> profileGraphsRef =
      new AtomicReference<>(Map.of());

  private final AtomicBoolean checkStdVocabRef = new AtomicBoolean(true);
  private final List<Runnable> onLoadedCallbacks = new CopyOnWriteArrayList<>();

  /**
   * Per-config-source schema cache for git-style nearest-config resolution: a document is validated
   * against the nearest {@code opencgmes.jsonc} above it. Keyed by resolved config-file path. When
   * no config is found, or a config declares no schemas, there is no workspace schema and the
   * document is validated syntax-only (there is no bundled default schema). The primary config's
   * entry is served from the {@code *Ref} fields above rather than this map; only <em>other</em>
   * configs found below the root land here. Cleared on every reload.
   */
  private final Map<String, WorkspaceSchema> workspaceSchemaCache = new ConcurrentHashMap<>();

  /** Cache key of the primary (workspace-root) config, set on each load. */
  private volatile String primaryConfigKey;

  /** Per-query timeout for fetching a schema from a remote SPARQL endpoint. */
  private static final Duration REMOTE_TIMEOUT = Duration.ofSeconds(30);

  /**
   * How long a failed endpoint load is negatively cached before a retry is allowed. Shortened by
   * tests.
   */
  static volatile Duration failureTtl = Duration.ofSeconds(30);

  /**
   * Extensions a local {@code # [endpoint=...]} directive must have to be loaded as a schema.
   * Anything else (a CIMXML {@code .xml} model, {@code .nt}/{@code .nq}/{@code .trig} data) is
   * instance data for notebook execution, not a schema — see {@link #resolveSchema}.
   */
  private static final Set<String> SCHEMA_FILE_EXTENSIONS = Set.of("ttl", "rdf", "owl");

  /** Schemas loaded from a {@code # [endpoint=...]} directive, keyed by resolved source. */
  private final Map<String, ResolvedSchema> endpointCache = new ConcurrentHashMap<>();

  /**
   * Endpoint sources whose load failed, mapped to the {@link System#nanoTime()} after which a retry
   * is allowed. A negative cache avoids re-fetching every keystroke, but it expires after {@link
   * #failureTtl} so a transient outage doesn't disable the cell for the whole session.
   */
  private final Map<String, Long> failedEndpoints = new ConcurrentHashMap<>();

  /**
   * The workspace each snapshot read so far loads as, for snapshot links that do not name it. A
   * snapshot is immutable, so an entry never goes stale.
   */
  private final Map<RdfArchitectSource, String> snapshotWorkspaces = new ConcurrentHashMap<>();

  /**
   * Remote sources whose async load is in progress, so keystrokes don't resubmit it — mapped to the
   * {@link #rdfArchitectGeneration} the load was started in, so that a load of a previous
   * RDFArchitect connection cannot release the claim of one started since (see {@link #claim}).
   */
  private final Map<String, Long> inFlightEndpoints = new ConcurrentHashMap<>();

  private volatile Path workspaceRoot;
  private final AtomicReference<LanguageClient> client = new AtomicReference<>();

  // ---- API -------------------------------------------------------------------------------

  void setClient(LanguageClient client) {
    this.client.set(client);
  }

  /** Registers a callback invoked (on the schema-loader thread) after each successful load. */
  void addOnLoadedCallback(Runnable callback) {
    onLoadedCallbacks.add(callback);
  }

  /** Starts an asynchronous schema load from the given workspace root. */
  void loadAsync(Path workspaceRoot) {
    this.workspaceRoot = workspaceRoot;
    executor.submit(() -> loadSync(workspaceRoot));
  }

  /** Triggers a reload using the previously-set workspace root. */
  void reloadAsync() {
    Path root = workspaceRoot;
    if (root != null) {
      executor.submit(() -> loadSync(root));
    }
  }

  /** Returns the loaded API, or empty if no schema has been successfully loaded yet. */
  Optional<SparqlValidationApi> getApi() {
    return Optional.ofNullable(apiRef.get());
  }

  /** Returns the strictness level from the last successfully loaded config. */
  StrictnessLevel strictnessLevel() {
    return levelRef.get();
  }

  /** Returns the definition index, or empty if the schema has not been loaded yet. */
  Optional<DefinitionIndex> getDefinitionIndex() {
    return Optional.ofNullable(defRef.get());
  }

  /**
   * Returns the per-graph profile scope derived from {@code namedGraphs} in the config, or an empty
   * map when no mapping is configured (in which case validation uses all profiles).
   */
  Map<Node, Collection<VersionIri>> namedGraphScope() {
    return namedGraphRef.get();
  }

  /**
   * Resolves the schema a document should be validated against — {@link #schemaSourceOf} followed
   * by {@link #resolveFrom}. Callers that also need to know <em>whether</em> the endpoint is a
   * schema source (to tell a failed endpoint apart from one that never was one) should call the two
   * separately.
   *
   * @param endpoint the {@code # [endpoint=...]} value, or {@code null} for the workspace schema
   * @param docDir the document's own directory, used for config discovery and relative endpoints
   */
  Optional<ResolvedSchema> resolveSchema(String endpoint, Path docDir) {
    return resolveSchema(endpoint == null ? List.of() : List.of(endpoint), docDir);
  }

  /** {@link #resolveSchema(String, Path)} over all of a document's directives. */
  Optional<ResolvedSchema> resolveSchema(List<String> endpoints, Path docDir) {
    return resolveFrom(schemaSourceOf(endpoints, docDir), docDir);
  }

  /** Single-directive form of {@link #schemaSourceOf(List, Path)}. */
  SchemaSource schemaSourceOf(String endpoint, Path docDir) {
    return schemaSourceOf(endpoint == null ? List.of() : List.of(endpoint), docDir);
  }

  /**
   * The source a document's directives load their schema from — a model held in a running
   * RDFArchitect (an {@link RdfArchitectDirective#SCHEME}-prefixed value), a remote SPARQL endpoint
   * URL, or a union of local {@code .ttl}/{@code .rdf}/{@code .owl} files (several directives and
   * glob patterns like {@code ./rdf/*.ttl} name multiple files) — or {@code null} when the
   * directives name no schema at all and the document's workspace schema applies instead. That is
   * the case for a blank directive, and for these notebook-specific ones:
   *
   * <ul>
   *   <li><b>Instance data.</b> The same directive is also the cell's execution target, which may
   *       be a CIMXML model or an {@code .nt}/{@code .nq}/{@code .trig} dump. Loading data as a
   *       schema would turn every term in the cell into a false diagnostic. In a multi-file union,
   *       instance-data files are skipped and only the schema files load.
   *   <li><b>An unresolvable connection name.</b> Names with no matching {@code "cimnotebook"}
   *       connection, or whose connection declares no remote URL, have no schema to offer.
   *   <li><b>Conflicting directives.</b> Several directives are meaningful only as a union of
   *       files; two URLs, two connection names, or a mix of kinds carry no single schema (the
   *       client refuses to execute such cells for the same reason).
   * </ul>
   */
  SchemaSource schemaSourceOf(List<String> endpoints, Path docDir) {
    List<String> directives =
        endpoints == null
            ? List.of()
            : endpoints.stream().filter(e -> e != null && !e.isBlank()).toList();
    if (directives.isEmpty()) {
      return null;
    }
    if (directives.size() == 1) {
      String endpoint = directives.get(0);
      if (endpoint.startsWith(RdfArchitectDirective.SCHEME)) {
        return SchemaSource.rdfArchitect(endpoint.substring(RdfArchitectDirective.SCHEME.length()));
      }
      if (isRemote(endpoint)) {
        return SchemaSource.remote(endpoint);
      }
      if (looksLikeConnectionName(endpoint)) {
        // Notebook cells may name a connection from the "cimnotebook" config section instead of a
        // URL or file. Resolving it here keeps validation and execution agreeing on what the
        // directive means: the schema loads from the connection's endpoint.
        // A connection declaring "schema": "workspace" serves data only, so it has no schema to
        // offer and the cell keeps its workspace schema.
        NotebookConnection connection =
            NotebookConfigLoader.forDirectory(docDir).config().byName(endpoint);
        return connection != null
                && !connection.usesWorkspaceSchema()
                && connection.url() != null
                && isRemote(connection.url())
            ? SchemaSource.remote(connection.url())
            : null;
      }
    } else if (!directives.stream().allMatch(SchemaManager::looksLikeFile)) {
      return null; // conflicting directives — see the javadoc
    }
    List<Path> schemaFiles = resolveSchemaFiles(directives, docDir);
    return schemaFiles.isEmpty() ? null : SchemaSource.localFiles(schemaFiles);
  }

  /**
   * Resolves file directives to the schema files they name: glob patterns expand to their matches,
   * plain paths resolve as-is (existence is checked at load time so a missing file still warns),
   * and non-schema files — instance data — are skipped.
   */
  private List<Path> resolveSchemaFiles(List<String> directives, Path docDir) {
    var files = new LinkedHashSet<Path>();
    for (String directive : directives) {
      if (FileGlobs.isPattern(directive)) {
        Path base = docDir != null ? docDir : workspaceRoot;
        try {
          FileGlobs.expand(directive, base).stream()
              .filter(SchemaManager::isSchemaFile)
              .forEach(files::add);
        } catch (PatternSyntaxException e) {
          LOG.debug("Ignoring invalid endpoint pattern {}: {}", directive, e.getMessage());
        }
        continue;
      }
      Path file = resolveLocalEndpoint(directive, docDir);
      if (isSchemaFile(file)) {
        files.add(file);
      } else {
        LOG.debug("Endpoint directive {} is not a schema file; using the workspace schema", file);
      }
    }
    return List.copyOf(files);
  }

  /**
   * Loads the schema from a {@link #schemaSourceOf} result, caching it by source; {@code null} —
   * i.e. no schema source — falls back to the document's workspace schema (the nearest {@code
   * opencgmes.jsonc} above it). Empty when nothing applies: no config, a config without schemas, or
   * an endpoint that is still loading or failed — the caller then validates syntax-only.
   */
  Optional<ResolvedSchema> resolveFrom(SchemaSource source, Path docDir) {
    if (source == null) {
      return workspaceSchemaFor(docDir).map(WorkspaceSchema::toResolvedSchema);
    }
    if (source.isRdfArchitect()) {
      String key = RdfArchitectDirective.SCHEME + source.rdfArchitect();
      return resolveAsync(key, generation -> loadRdfArchitect(key, generation));
    }
    return source.isRemote() ? resolveRemote(source.remoteUrl()) : resolveLocal(source.files());
  }

  /**
   * Whether a directive could be a named connection: no path separators, no extension dot, no glob
   * metacharacters. Only such directives pay for a config lookup; files virtually always have an
   * extension, so "model.xml" never does, while "local-fuseki" does. (A connection whose name
   * contains a dot or slash is not resolvable from a directive — documented limitation.)
   */
  private static boolean looksLikeConnectionName(String endpoint) {
    return !endpoint.contains("/")
        && !endpoint.contains("\\")
        && !endpoint.contains(".")
        && !FileGlobs.isPattern(endpoint);
  }

  /** Whether a directive is file-ish: not a remote URL and not a plausible connection name. */
  private static boolean looksLikeFile(String endpoint) {
    return !isRemote(endpoint) && !looksLikeConnectionName(endpoint);
  }

  /** Whether a local endpoint directive names a schema file (vs instance data — see above). */
  private static boolean isSchemaFile(Path file) {
    Path fileName = file.getFileName();
    String name = fileName != null ? fileName.toString() : "";
    int dot = name.lastIndexOf('.');
    String extension = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    return SCHEMA_FILE_EXTENSIONS.contains(extension);
  }

  /**
   * Resolves the {@link WorkspaceSchema} for a document directory using git-style nearest-config
   * discovery: the nearest {@code opencgmes.jsonc} at or above {@code docDir} wins. Returns empty
   * when no config is found, the config declares no schemas, or the schema has not loaded / failed
   * to load — in all of which cases the caller validates syntax-only. The primary (workspace-root)
   * config is served from the cached primary schema; other configs are built lazily and cached.
   *
   * @param docDir the document's directory, or {@code null} to use the primary workspace schema
   */
  Optional<WorkspaceSchema> workspaceSchemaFor(Path docDir) {
    if (docDir == null) {
      // Read once: a reload that finds no config clears the field, and a second read would then
      // hand a null to Path.of.
      String primary = primaryConfigKey;
      if (primary == null) {
        return Optional.empty();
      }
      checkForEdits(configLiveKey(Path.of(primary)));
      retryRdfArchitectIfDue(primary);
      return primarySchema();
    }
    Optional<Path> configFile = ConfigLoader.discoverFile(docDir);
    if (configFile.isEmpty()) { // no config → syntax-only
      return Optional.empty();
    }
    String key = configFile.get().toString();
    checkForEdits(configLiveKey(configFile.get()));
    retryRdfArchitectIfDue(key);
    if (key.equals(primaryConfigKey)) {
      return primarySchema();
    }
    WorkspaceSchema ws = workspaceSchemaCache.computeIfAbsent(key, this::buildForKey);
    return ws.api() == null ? Optional.empty() : Optional.of(ws);
  }

  /**
   * Result of {@link #schemaFilesFor(Path)}: the discovered config file and the schema files it
   * declares.
   */
  record SchemaFiles(Path configFile, List<Path> files) {}

  /**
   * Resolves the schema files the nearest {@code opencgmes.jsonc} declares for {@code docDir}
   * (falling back to the workspace root when {@code docDir} is {@code null}), without parsing them.
   * Empty when no config is found, the config declares no schemas, or resolution fails. Editor
   * integrations use this to hand the workspace schema to external tools (e.g. "Send Schema to
   * RDFArchitect").
   */
  Optional<SchemaFiles> schemaFilesFor(Path docDir) {
    Path start = docDir != null ? docDir : workspaceRoot;
    if (start == null) {
      return Optional.empty();
    }
    Optional<Path> configFile = ConfigLoader.discoverFile(start);
    if (configFile.isEmpty()) {
      return Optional.empty();
    }
    try {
      List<Path> files =
          SchemaLoader.resolveSchemaFiles(
              ConfigLoader.load(configFile.get()), configFile.get().toAbsolutePath().getParent());
      return files.isEmpty()
          ? Optional.empty()
          : Optional.of(new SchemaFiles(configFile.get(), files));
    } catch (Exception e) {
      LOG.warn("Could not resolve schema files for {}: {}", configFile.get(), e.getMessage());
      return Optional.empty();
    }
  }

  /**
   * Resolves the nearest config's {@code checkStandardVocabulary} flag for {@code docDir},
   * independent of whether a schema actually loaded. Used by the syntax-only fallback so a config's
   * {@code "standardVocabulary": "ignore"} is still honoured when no schema is available. Defaults
   * to {@code true} (checking enabled) when no config applies.
   */
  boolean checkStandardVocabularyFor(Path docDir) {
    if (docDir == null) {
      return checkStdVocabRef.get();
    }
    Optional<Path> configFile = ConfigLoader.discoverFile(docDir);
    if (configFile.isEmpty()) {
      return true; // no config → default (check enabled)
    }
    String key = configFile.get().toString();
    if (key.equals(primaryConfigKey)) {
      return checkStdVocabRef.get();
    }
    return workspaceSchemaCache.computeIfAbsent(key, this::buildForKey).checkStandardVocab();
  }

  /**
   * Synthesizes the primary workspace schema from the {@code *Ref} fields, or empty if unloaded.
   */
  private Optional<WorkspaceSchema> primarySchema() {
    SparqlValidationApi api = apiRef.get();
    if (api == null) {
      return Optional.empty();
    }
    return Optional.of(
        new WorkspaceSchema(
            api,
            levelRef.get(),
            rulesRef.get(),
            defRef.get(),
            namedGraphRef.get(),
            checkStdVocabRef.get(),
            profileGraphsRef.get()));
  }

  /**
   * Builds (and notifies on failure) the schema for a non-primary config key.
   *
   * <p>Runs on whichever thread asked for the schema — an LSP request thread, for validation,
   * hover, completion and definition alike. A config that names RDFArchitect is therefore loaded in
   * the background instead: reading an instance that is slow or down would hold that thread for a
   * full {@link #REMOTE_TIMEOUT} per request. The primary config avoids this by loading on the
   * schema executor.
   */
  private WorkspaceSchema buildForKey(String key) {
    try {
      Path configFile = Path.of(key);
      CimvocabcheckConfig config = ConfigLoader.load(configFile);
      if (namesRdfArchitect(config)) {
        return startRdfArchitectLoad(key, configFile, config);
      }
      return buildSchemaForConfig(configFile, config);
    } catch (Exception e) {
      LOG.error("Failed to load schema for {}: {}", key, e.getMessage(), e);
      notify(
          MessageType.Error,
          "CIMVocabCheck: schema load failed for " + key + " — " + e.getMessage());
      // Even when the schema fails to load, honour the config's standard-vocabulary flag so
      // the syntax-only fallback still respects "standardVocabulary": "ignore".
      return noSchemaWorkspace(readCheckStandardVocab(Path.of(key)));
    }
  }

  /**
   * Kicks off a config's RDFArchitect load on the endpoint pool, and answers syntax-only until it
   * lands — the open documents are revalidated then. A load already running, or one that failed
   * within {@link #failureTtl}, is not repeated.
   */
  private WorkspaceSchema startRdfArchitectLoad(
      String key, Path configFile, CimvocabcheckConfig config) {
    WorkspaceSchema pending = noSchemaWorkspace(config.checkStandardVocabulary());
    String liveKey = configLiveKey(configFile);
    if (isFailed(liveKey)) {
      return pending;
    }
    long generation = claim(liveKey);
    if (generation == NOT_CLAIMED) {
      return pending;
    }
    endpointExecutor.submit(
        () -> {
          try {
            WorkspaceSchema loaded = buildSchemaFromRdfArchitect(config, configFile, false);
            if (ifCurrent(generation, () -> workspaceSchemaCache.put(key, loaded))
                && loaded.api() != null) {
              fireOnLoaded();
            }
          } finally {
            inFlightEndpoints.remove(liveKey, generation);
          }
        });
    return pending;
  }

  /**
   * Retries a config's RDFArchitect load once its failure window has passed.
   *
   * <p>An instance that was briefly unreachable would otherwise leave the workspace syntax-only
   * until the config file is edited or a window is connected — a file that fails to load is the
   * same every time, but a network that fails is not. The retry is quiet: one report of an instance
   * being down is news, one every {@link #failureTtl} is not.
   */
  private void retryRdfArchitectIfDue(String configKey) {
    Path configFile = Path.of(configKey);
    String liveKey = configLiveKey(configFile);
    Long expiry = failedEndpoints.get(liveKey);
    if (expiry == null
        || expiry - System.nanoTime() > 0
        || !failedEndpoints.remove(liveKey, expiry)) {
      return;
    }
    LOG.info("Retrying the RDFArchitect schema of {}", configKey);
    refreshConfigSchemaAsync(configFile);
  }

  /**
   * Re-reads the RDFArchitect schema of one config in the background, without announcing it: after
   * an edit over there, or once a failed load may be retried.
   *
   * <p>Only that config's schema is rebuilt. Reloading the workspace instead would re-parse every
   * other schema and drop the cached ones of other configs — so documents under them would fall
   * back to a syntax check, and their loads announce themselves again, on every edit made in
   * RDFArchitect. The schema being replaced is served until then, and kept when the instance does
   * not answer, as a directive's is.
   */
  private void refreshConfigSchemaAsync(Path configFile) {
    String liveKey = configLiveKey(configFile);
    long generation = claim(liveKey);
    if (generation == NOT_CLAIMED) {
      return;
    }
    endpointExecutor.submit(
        () -> {
          try {
            refreshConfigSchema(configFile, generation);
          } finally {
            inFlightEndpoints.remove(liveKey, generation);
          }
        });
  }

  private void refreshConfigSchema(Path configFile, long generation) {
    CimvocabcheckConfig config;
    try {
      config = ConfigLoader.load(configFile);
    } catch (Exception e) {
      LOG.debug("Could not refresh the RDFArchitect schema of {}: {}", configFile, e.getMessage());
      return;
    }
    // The config may have stopped naming RDFArchitect since; the reload that edit triggers
    // rebuilds it.
    if (!namesRdfArchitect(config)) {
      return;
    }
    Optional<WorkspaceSchema> read = readSchemaFromRdfArchitect(config, configFile, true);
    if (read.isEmpty()) {
      return; // not answered: keep serving what was read before
    }
    WorkspaceSchema loaded = read.get();
    String key = configFile.toString();
    boolean published =
        ifCurrent(
            generation,
            () -> {
              if (key.equals(primaryConfigKey)) {
                publishPrimary(loaded, true);
              } else {
                workspaceSchemaCache.put(key, loaded);
              }
            });
    if (published && loaded.api() != null) {
      fireOnLoaded();
    }
  }

  /** Whether a config takes its schema from RDFArchitect rather than from files. */
  private static boolean namesRdfArchitect(CimvocabcheckConfig config) {
    return config.rdfArchitect() != null && !config.rdfArchitect().isBlank();
  }

  /** Best-effort read of a config's standard-vocabulary flag; defaults to {@code true} on error. */
  private static boolean readCheckStandardVocab(Path configFile) {
    try {
      return ConfigLoader.load(configFile).checkStandardVocabulary();
    } catch (Exception e) {
      return true;
    }
  }

  /** A {@link WorkspaceSchema} carrying no schema — documents fall back to a syntax-only check. */
  private static WorkspaceSchema noSchemaWorkspace() {
    return noSchemaWorkspace(true);
  }

  private static WorkspaceSchema noSchemaWorkspace(boolean checkStandardVocab) {
    return new WorkspaceSchema(
        null, StrictnessLevel.DEFAULT, RuleSeverities.NONE, null, Map.of(), checkStandardVocab);
  }

  private static boolean isRemote(String endpoint) {
    return endpoint.startsWith("http://") || endpoint.startsWith("https://");
  }

  private Path resolveLocalEndpoint(String endpoint, Path docDir) {
    Path p = Path.of(endpoint);
    if (p.isAbsolute()) {
      return p.normalize();
    }
    Path base = docDir != null ? docDir : workspaceRoot;
    return base != null ? base.resolve(endpoint).normalize() : p.normalize();
  }

  /** Loads a schema from local files synchronously (fast); caches success and failure. */
  private Optional<ResolvedSchema> resolveLocal(List<Path> files) {
    String key = files.stream().map(Path::toString).collect(Collectors.joining("\n"));
    ResolvedSchema cached = endpointCache.get(key);
    if (cached != null) {
      return Optional.of(cached);
    }
    if (isFailed(key)) {
      return Optional.empty();
    }
    try {
      List<Path> missing = files.stream().filter(f -> !Files.isRegularFile(f)).toList();
      if (!missing.isEmpty()) {
        fail(
            key,
            MessageType.Warning,
            "CIMVocabCheck: endpoint schema file not found: " + describeFiles(missing));
        return Optional.empty();
      }
      // loadIndexWithSources (rather than loadIndex) keeps the VersionIri → Path mapping so a
      // DefinitionIndex can be built below — go-to-definition on a local-file endpoint must jump
      // into that real file, not fall back to the remote-only EndpointDefinitionPeek.
      var loaded = CgmesSchemaLoader.fromFiles(files).loadIndexWithSources();
      var defIndex = DefinitionIndex.build(loaded.index(), loaded.sourcePaths());
      ResolvedSchema schema = buildSchema(loaded.index(), Map.of(), defIndex);
      endpointCache.put(key, schema);
      LOG.info("Loaded endpoint schema from {}", describeFiles(files));
      return Optional.of(schema);
    } catch (Exception e) {
      fail(
          key,
          MessageType.Error,
          "CIMVocabCheck: failed to load schema from "
              + describeFiles(files)
              + " — "
              + e.getMessage());
      return Optional.empty();
    }
  }

  private static String describeFiles(List<Path> files) {
    return files.stream().map(Path::toString).collect(Collectors.joining(", "));
  }

  /**
   * Resolves a schema hosted on a remote SPARQL endpoint. The fetch (one enumeration query plus a
   * CONSTRUCT per profile graph) runs on the dedicated {@link #endpointExecutor} so neither the
   * validator thread nor workspace reloads block on it; open documents are revalidated once the
   * schema lands. Returns empty until then.
   */
  private Optional<ResolvedSchema> resolveRemote(String endpoint) {
    return resolveAsync(endpoint, generation -> loadRemoteEndpoint(endpoint));
  }

  /**
   * Serves a network-backed schema from the cache, kicking off {@code load} the first time it is
   * asked for. Returns empty until the load lands (open documents are revalidated then), and stays
   * empty for a failure window afterwards so a keystroke cannot re-trigger a failing fetch.
   *
   * @param load runs the load, given the generation it was {@linkplain #claim claimed} in
   */
  private Optional<ResolvedSchema> resolveAsync(String key, LongConsumer load) {
    ResolvedSchema cached = endpointCache.get(key);
    if (cached != null) {
      checkForEdits(key);
      return Optional.of(cached);
    }
    if (isFailed(key)) {
      return Optional.empty();
    }
    long generation = claim(key);
    if (generation != NOT_CLAIMED) {
      notify(MessageType.Info, "CIMVocabCheck: loading schema from " + describeSource(key) + " …");
      endpointExecutor.submit(() -> load.accept(generation));
    }
    return Optional.empty();
  }

  /**
   * Loads the schema for a {@code # [rdfarchitect=...]} document.
   *
   * <p>On a refetch, the schema read before stays cached until this one replaces it: documents keep
   * validating against it in the meantime, and keep doing so when the refetch fails.
   *
   * @param generation the generation {@code key} was claimed in; what a load of an earlier one
   *     brings back was read through a connection that is gone, and is dropped
   */
  private void loadRdfArchitect(String key, long generation) {
    String url = rdfArchitectRefOf(key);
    RdfArchitectConnection connection = rdfArchitect.get();
    try {
      RdfArchitectSource source =
          RdfArchitectSource.parse(url, connection == null ? null : connection.url());
      String stamp = liveStampOf(source, connection);
      EndpointSchema es = fetchRdfArchitect(source, connection);
      if (!es.hasSchema()) {
        // Unlike a failed read, this is an answer: the workspace holds no schema any more.
        if (ifCurrent(
            generation,
            () -> {
              endpointCache.remove(key);
              markFailed(key);
            })) {
          notify(
              MessageType.Warning,
              "CIMVocabCheck: RDFArchitect "
                  + source.describe()
                  + " "
                  + describeNoSchema(es)
                  + " — validating SPARQL syntax only.");
        }
        return;
      }
      ResolvedSchema schema =
          buildSchema(es.index(), es.namedGraphScope(), null, es.profileGraphs());
      if (!ifCurrent(
          generation,
          () -> {
            endpointCache.put(key, schema);
            rememberLiveSource(key, source, connection, stamp, () -> refetchDirectiveSchema(key));
          })) {
        return;
      }
      LOG.info(
          "Loaded schema from RDFArchitect {} ({} schema graph(s))",
          source.describe(),
          es.schemaGraphNames().size());
      notify(
          MessageType.Info,
          "CIMVocabCheck: schema loaded from RDFArchitect "
              + source.describe()
              + " — "
              + es.schemaGraphNames().size()
              + " schema graph(s).");
      fireOnLoaded();
    } catch (RuntimeException e) {
      LOG.warn("Failed to load schema from RDFArchitect {}: {}", url, e.getMessage());
      AtomicBoolean refetch = new AtomicBoolean();
      boolean current =
          ifCurrent(
              generation,
              () -> {
                LiveSource live = liveSources.get(key);
                refetch.set(endpointCache.containsKey(key));
                if (refetch.get() && live != null) {
                  // The edit that prompted this refetch is still unread: look again next poll.
                  live.stamp = null;
                }
              });
      if (current) {
        fail(
            key,
            MessageType.Error,
            (refetch.get()
                    ? "CIMVocabCheck: could not refresh the schema from RDFArchitect "
                    : "CIMVocabCheck: could not load the schema from RDFArchitect ")
                + url
                + " — "
                + e.getMessage()
                + (refetch.get() ? " — keeping the one loaded before." : ""));
      }
    } finally {
      inFlightEndpoints.remove(key, generation);
    }
  }

  // ---- Live RDFArchitect workspaces ----------------------------------------------------------

  /**
   * The RDFArchitect window an editor has connected, if any.
   *
   * <p>Workspaces live in a browser session, so reading the model as it is being edited means
   * borrowing that session: the embedded app hands its session id to the editor, the editor hands
   * it here, and schema fetches carry it. Without a connection only snapshots and full URLs resolve
   * — a bare workspace name has no instance to look in.
   *
   * @param url the instance's base URL
   * @param sessionId the value of that window's session cookie
   */
  record RdfArchitectConnection(String url, String sessionId) {}

  private final AtomicReference<RdfArchitectConnection> rdfArchitect = new AtomicReference<>();

  /**
   * Counts RDFArchitect connection changes. A load records the generation it started in, and
   * publishes what it read only while that generation is still current — a load that was running
   * when the connection changed read another session's workspaces. Changed, and checked against
   * publishing, under {@link #rdfArchitectLock}, so no publish can slip in between a change and the
   * clearing of the caches that goes with it.
   */
  private final AtomicLong rdfArchitectGeneration = new AtomicLong();

  private final Object rdfArchitectLock = new Object();

  /** What {@link #claim} answers for a source whose load is already running. */
  private static final long NOT_CLAIMED = -1;

  /** Live sources behind cached schemas, so edits in RDFArchitect can be noticed. */
  private final Map<String, LiveSource> liveSources = new ConcurrentHashMap<>();

  /** Document directory → the nearest config's {@code rdfArchitect} value ({@code ""} for none). */
  private final Map<Path, String> rdfArchitectRefCache = new ConcurrentHashMap<>();

  /**
   * How long a live workspace is served from cache before its change log is checked again. Long
   * enough that a burst of keystrokes does not poll RDFArchitect, short enough that an edit made
   * over there shows up while the user is still looking at the query. Shortened by tests.
   */
  static volatile Duration liveCheckInterval = Duration.ofSeconds(3);

  /**
   * A cached schema read from a live workspace, with the change stamp it had when it was read and
   * the earliest time to look for edits again.
   */
  private static final class LiveSource {
    private final RdfArchitectSource source;
    private final RdfArchitectConnection connection;
    private final Runnable onChanged;

    /** The change stamp the cached schema was read at; {@code null} when it could not be read. */
    private volatile String stamp;

    private final AtomicLong nextCheckAt = new AtomicLong();

    LiveSource(
        RdfArchitectSource source,
        RdfArchitectConnection connection,
        String stamp,
        Runnable onChanged) {
      this.source = source;
      this.connection = connection;
      this.onChanged = onChanged;
      this.stamp = stamp;
      this.nextCheckAt.set(System.nanoTime() + liveCheckInterval.toNanos());
    }

    /** Whether it is time to look for edits again; claims the check when it is. */
    boolean claimCheck() {
      long due = nextCheckAt.get();
      return due - System.nanoTime() <= 0
          && nextCheckAt.compareAndSet(due, System.nanoTime() + liveCheckInterval.toNanos());
    }
  }

  /**
   * Connects (or, with a {@code null} session, disconnects) the RDFArchitect window an editor is
   * showing. Everything read from RDFArchitect is dropped, since a different session sees different
   * workspaces, and open documents are revalidated against the new connection.
   */
  void connectRdfArchitect(String url, String sessionId) {
    RdfArchitectConnection connection =
        url == null || url.isBlank() || sessionId == null || sessionId.isBlank()
            ? null
            : new RdfArchitectConnection(stripTrailingSlash(url.trim()), sessionId.trim());
    RdfArchitectConnection previous = rdfArchitect.getAndSet(connection);
    if (Objects.equals(previous, connection)) {
      return;
    }
    forgetRdfArchitectSchemas();
    if (primaryFromRdfArchitect) {
      // Read through the previous session: until the reload has read it again through this one,
      // the workspace has no schema, rather than another session's.
      publishPrimary(noSchemaWorkspace(checkStdVocabRef.get()));
    }
    LOG.info(
        "RDFArchitect connection {}",
        connection == null ? "cleared" : "set to " + connection.url());
    reloadAsync();
    fireOnLoaded();
  }

  /**
   * Reads everything that comes from RDFArchitect again, in the background, as a reload does:
   * failures recorded so far are forgotten, so a workspace that did not exist a moment ago — the
   * one an editor has just imported — is looked for again at once.
   */
  void refreshRdfArchitect() {
    LOG.info("Reading RDFArchitect again, as an editor asked");
    reloadAsync();
  }

  /** The connected instance's URL, or empty when no editor has connected one. */
  Optional<String> connectedRdfArchitect() {
    return Optional.ofNullable(rdfArchitect.get()).map(RdfArchitectConnection::url);
  }

  /**
   * Where a document's schema comes from, when it comes from RDFArchitect.
   *
   * @param ref the reference as written, in the directive or the config
   * @param source the instance and workspace it resolves to, or {@code null} when it cannot be
   *     resolved here — a bare workspace name with no window connected names an instance only the
   *     editor knows about. For a snapshot link, its workspace is known once the snapshot was read
   */
  record RdfArchitectRef(String ref, RdfArchitectSource source) {}

  /**
   * Where a document's schema comes from when that is RDFArchitect, or empty when it comes from
   * anywhere else — schema files, a SPARQL endpoint, or nothing at all.
   *
   * <p>Answered from the document's own directive and the nearest config alone, without waiting for
   * (or triggering) a schema load: editor integrations ask this to decide whether a term should
   * navigate into RDFArchitect, and that decision must not depend on how far a background load has
   * got.
   *
   * <p>A reference that cannot be resolved to an instance still answers <em>yes</em>, with a null
   * {@link RdfArchitectRef#source()}. Saying "not RDFArchitect" there would be wrong and, worse,
   * invisible: the terms would simply stop being navigable, with nothing to explain why. The editor
   * knows which instance it is showing and fills that gap in.
   *
   * @param schemaSource the document's schema source as {@link #schemaSourceOf} returns it, or
   *     {@code null} when it declares none
   * @param docDir the document's directory, for config discovery
   */
  Optional<RdfArchitectRef> rdfArchitectRefFor(SchemaSource schemaSource, Path docDir) {
    String ref;
    if (schemaSource != null && schemaSource.isRdfArchitect()) {
      ref = schemaSource.rdfArchitect();
    } else if (schemaSource != null) {
      ref = null; // a plain "# [endpoint=...]" document: not RDFArchitect-backed
    } else {
      ref = configuredRdfArchitect(docDir);
    }
    if (ref == null || ref.isBlank()) {
      return Optional.empty();
    }
    RdfArchitectConnection connection = rdfArchitect.get();
    try {
      String base = connection == null ? null : connection.url();
      RdfArchitectSource source = RdfArchitectSource.parse(ref, base);
      String loadedAs = snapshotWorkspaces.get(source);
      return Optional.of(
          new RdfArchitectRef(
              ref,
              loadedAs == null
                  ? source
                  : new RdfArchitectSource(source.baseUrl(), loadedAs, source.snapshot())));
    } catch (IllegalArgumentException e) {
      // A bare workspace name with no window connected: which instance holds it is the editor's to
      // say, not ours.
      return Optional.of(new RdfArchitectRef(ref, null));
    }
  }

  /**
   * The {@code rdfArchitect} value of the nearest config, or {@code null} when there is none.
   *
   * <p>Cached per directory, because {@link #rdfArchitectRefFor} asks on every go-to-definition
   * request — which both editors resolve while the user is merely hovering — and answering means
   * walking up to the nearest {@code opencgmes.jsonc} and parsing it. The cache is dropped on every
   * reload, i.e. whenever a config file changes.
   */
  private String configuredRdfArchitect(Path docDir) {
    Path start = docDir != null ? docDir : workspaceRoot;
    if (start == null) {
      return null;
    }
    String ref = rdfArchitectRefCache.computeIfAbsent(start, SchemaManager::readRdfArchitect);
    return ref.isEmpty() ? null : ref;
  }

  /** The nearest config's {@code rdfArchitect} value, or {@code ""} for "none" (a cacheable no). */
  private static String readRdfArchitect(Path docDir) {
    Optional<Path> configFile = ConfigLoader.discoverFile(docDir);
    if (configFile.isEmpty()) {
      return "";
    }
    try {
      String ref = ConfigLoader.load(configFile.get()).rdfArchitect();
      return ref == null ? "" : ref;
    } catch (Exception e) {
      return "";
    }
  }

  /**
   * Drops everything read from RDFArchitect, when the connection changes — another session holds
   * different workspaces — and on every reload, after which a config may name another workspace or
   * none at all. Loads still running were started for what came before: they no longer publish what
   * they read, and their claims are released so the loads for what is current can start straight
   * away.
   *
   * @return the generation loads started from now on belong to
   */
  private long forgetRdfArchitectSchemas() {
    synchronized (rdfArchitectLock) {
      final long generation = rdfArchitectGeneration.incrementAndGet();
      liveSources.clear();
      endpointCache.keySet().removeIf(key -> key.startsWith(RdfArchitectDirective.SCHEME));
      failedEndpoints.keySet().removeIf(key -> key.startsWith(RdfArchitectDirective.SCHEME));
      inFlightEndpoints
          .keySet()
          .removeIf(
              key -> key.startsWith(RdfArchitectDirective.SCHEME) || key.startsWith(CONFIG_KEY));
      workspaceSchemaCache.clear();
      return generation;
    }
  }

  /**
   * Claims the load of {@code key}, so that keystrokes do not start it again while it runs.
   *
   * @return the generation the load belongs to, or {@link #NOT_CLAIMED} when one is running
   */
  private long claim(String key) {
    long generation = rdfArchitectGeneration.get();
    return inFlightEndpoints.putIfAbsent(key, generation) == null ? generation : NOT_CLAIMED;
  }

  /**
   * Publishes what a load read, unless the RDFArchitect connection has changed or the workspace has
   * been reloaded since {@code generation}.
   *
   * @return whether it was published
   */
  private boolean ifCurrent(long generation, Runnable publish) {
    synchronized (rdfArchitectLock) {
      if (generation != rdfArchitectGeneration.get()) {
        LOG.debug("Dropping a schema read for a previous RDFArchitect connection or config");
        return false;
      }
      publish.run();
      return true;
    }
  }

  /**
   * The change stamp of a live source, read <em>before</em> its content is fetched.
   *
   * <p>Order matters: a stamp taken after the fetch would already include an edit made while the
   * fetch was running, and that edit would then never be noticed. Taken before, such an edit merely
   * costs one redundant refetch.
   *
   * @return the stamp, or {@code null} when there is none to compare against: a snapshot is
   *     immutable, and a change log that could not be read is read again on the next poll
   */
  private String liveStampOf(RdfArchitectSource source, RdfArchitectConnection connection) {
    try {
      return RdfArchitectSchemaLoader.changeStamp(
          source, REMOTE_TIMEOUT, sessionFor(source, connection));
    } catch (RuntimeException e) {
      LOG.debug("Could not read the change stamp of {}: {}", source.describe(), e.getMessage());
      return null;
    }
  }

  /** Reads {@code source}, and remembers which workspace a snapshot link turned out to name. */
  private EndpointSchema fetchRdfArchitect(
      RdfArchitectSource source, RdfArchitectConnection connection) {
    EndpointSchema es =
        RdfArchitectSchemaLoader.load(source, REMOTE_TIMEOUT, sessionFor(source, connection));
    if (source.workspace() == null) {
      snapshotWorkspaces.put(source, es.workspace());
    }
    return es;
  }

  /**
   * The session to read {@code source} with: the connected one only when the source names the very
   * instance that session belongs to.
   *
   * <p>A session id is a credential for one instance. A config may name another instance outright
   * ({@code "rdfArchitect": "https://other/?workspace=x"}), and sending the editor's session there
   * would hand it to a host that has no business seeing it — and could not use it anyway.
   */
  private static String sessionFor(RdfArchitectSource source, RdfArchitectConnection connection) {
    return connection != null && connection.url().equals(source.baseUrl())
        ? connection.sessionId()
        : null;
  }

  /**
   * Records what a cached RDFArchitect schema was read from, so edits to it can be noticed.
   *
   * @param stamp the change stamp from {@link #liveStampOf} taken before the content was read, or
   *     {@code null} when it could not be read — the source is still watched, and the first stamp
   *     that can be read counts as a change, since an edit may have slipped in unnoticed
   * @param onChanged rebuilds that schema — refetching the one document source for a directive, the
   *     one config's schema for a config
   */
  private void rememberLiveSource(
      String key,
      RdfArchitectSource source,
      RdfArchitectConnection connection,
      String stamp,
      Runnable onChanged) {
    if (source.snapshot() != null) {
      liveSources.remove(key); // immutable: nothing to watch
      return;
    }
    liveSources.put(key, new LiveSource(source, connection, stamp, onChanged));
  }

  /**
   * Notices edits made in RDFArchitect since a live schema was read, without blocking the caller:
   * the change log is polled at most every {@link #liveCheckInterval}, and only a stamp that
   * actually moved triggers a refetch (and then a revalidation of the open documents).
   */
  private void checkForEdits(String key) {
    LiveSource live = liveSources.get(key);
    if (live == null || !live.claimCheck()) {
      return;
    }
    endpointExecutor.submit(
        () -> {
          String stamp = liveStampOf(live.source, live.connection);
          if (stamp == null || stamp.equals(live.stamp)) {
            return;
          }
          LOG.info("RDFArchitect {} changed — reloading the schema", live.source.describe());
          live.stamp = stamp;
          live.onChanged.run();
        });
  }

  /** Prefix of {@link #configLiveKey}. */
  private static final String CONFIG_KEY = "config:";

  /** Cache key for the live source behind a config's schema. */
  private static String configLiveKey(Path configFile) {
    return CONFIG_KEY + configFile;
  }

  /**
   * Re-reads the schema of a {@code # [rdfarchitect=...]} document after an edit over there. The
   * schema it replaces is served until then.
   */
  private void refetchDirectiveSchema(String key) {
    long generation = claim(key);
    if (generation != NOT_CLAIMED) {
      loadRdfArchitect(key, generation);
    }
  }

  /** The reference behind an {@code rdfarchitect:} cache key. */
  private static String rdfArchitectRefOf(String key) {
    return key.substring(RdfArchitectDirective.SCHEME.length());
  }

  private static String stripTrailingSlash(String url) {
    String stripped = url;
    while (stripped.endsWith("/")) {
      stripped = stripped.substring(0, stripped.length() - 1);
    }
    return stripped;
  }

  /** How a schema source reads in a user-facing message. */
  private static String describeSource(String key) {
    return key.startsWith(RdfArchitectDirective.SCHEME)
        ? "RDFArchitect " + key.substring(RdfArchitectDirective.SCHEME.length())
        : "endpoint " + key;
  }

  private void loadRemoteEndpoint(String endpoint) {
    try {
      EndpointSchema es = EndpointSchemaLoader.loadFromEndpoint(endpoint, REMOTE_TIMEOUT);
      if (!es.hasSchema()) {
        // Reachable, but no CIM schema graphs to validate against. Negatively cache it so we
        // don't re-fetch on every keystroke; the document falls back to syntax-only checking.
        markFailed(endpoint);
        notify(
            MessageType.Warning,
            "CIMVocabCheck: endpoint "
                + endpoint
                + " "
                + describeNoSchema(es)
                + " — validating SPARQL syntax only.");
        return;
      }
      ResolvedSchema schema =
          buildSchema(es.index(), es.namedGraphScope(), null, es.profileGraphs());
      endpointCache.put(endpoint, schema);
      LOG.info(
          "Loaded schema from endpoint {} ({} instance graph(s) auto-mapped, {} unmatched, {}"
              + " schema graph(s))",
          endpoint,
          es.instanceGraphsMapped(),
          es.unmatchedGraphs().size(),
          es.schemaGraphNames().size());
      notify(
          MessageType.Info,
          "CIMVocabCheck: schema loaded from endpoint "
              + endpoint
              + " — "
              + es.instanceGraphsMapped()
              + " instance graph(s) auto-mapped to profiles, "
              + es.schemaGraphNames().size()
              + " schema graph(s) detected.");
      if (!es.unmatchedGraphs().isEmpty()) {
        notify(
            MessageType.Warning,
            "CIMVocabCheck: could not auto-detect a CGMES profile for "
                + es.unmatchedGraphs().size()
                + " named graph(s); terms in "
                + (es.unmatchedGraphs().size() == 1 ? "it" : "them")
                + " will be reported as unknown. Graph(s): "
                + describeGraphs(es.unmatchedGraphs()));
      }
      fireOnLoaded(); // revalidate open documents so the cell gets its diagnostics
    } catch (Exception e) {
      LOG.error("Failed to load schema from endpoint {}: {}", endpoint, e.getMessage(), e);
      markFailed(endpoint);
      notify(
          MessageType.Error,
          "CIMVocabCheck: failed to load schema from endpoint "
              + endpoint
              + " — "
              + e.getMessage());
    } finally {
      inFlightEndpoints.remove(endpoint);
    }
  }

  /**
   * Describes why an endpoint yielded no schema, distinguishing "no schema-like graphs at all" from
   * "schema graphs were found but none resolved to a registered CIM profile" (most commonly an
   * unrecognized {@code cim} namespace — see the {@code cimNamespaces} setting in {@code
   * opencgmes.jsonc}).
   */
  private static String describeNoSchema(EndpointSchema es) {
    if (es.schemaGraphNames().isEmpty()) {
      return "exposes no CIM schema graphs";
    }
    return "exposes "
        + es.schemaGraphNames().size()
        + " schema graph(s), but none resolved to a registered CIM profile"
        + (es.unresolvedReason() != null ? " — " + es.unresolvedReason() : "");
  }

  /** Renders up to a few graph names for a warning message, eliding the rest. */
  private static String describeGraphs(List<Node> graphs) {
    int shown = Math.min(graphs.size(), 3);
    var sb = new StringBuilder();
    for (int i = 0; i < shown; i++) {
      if (i > 0) {
        sb.append(", ");
      }
      sb.append('<').append(graphs.get(i).getURI()).append('>');
    }
    if (graphs.size() > shown) {
      sb.append(", … (").append(graphs.size() - shown).append(" more)");
    }
    return sb.toString();
  }

  /**
   * Builds a {@link ResolvedSchema} from an index, using default prefixes and the given scope.
   *
   * @param definitionIndex go-to-definition source index, or {@code null} when {@code index} has no
   *     backing source file (a remote SPARQL endpoint schema).
   */
  private ResolvedSchema buildSchema(
      RdfsSchemaIndex index,
      Map<Node, Collection<VersionIri>> scope,
      DefinitionIndex definitionIndex) {
    return buildSchema(index, scope, definitionIndex, Map.of());
  }

  /**
   * Builds a {@link ResolvedSchema} from an index read out of a graph store.
   *
   * @param profileGraphs profile version IRI → the graph declaring it, so a term declared in
   *     several profiles can be opened in the one the user picks
   */
  private ResolvedSchema buildSchema(
      RdfsSchemaIndex index,
      Map<Node, Collection<VersionIri>> scope,
      DefinitionIndex definitionIndex,
      Map<VersionIri, String> profileGraphs) {
    var prefixes = DefaultPrefixes.withDetectedCimPrefix(DefaultPrefixes.BUILT_IN, index);
    var api = new SparqlValidationApi(index, prefixes, checkStdVocabRef.get());
    return new ResolvedSchema(
        api, levelRef.get(), rulesRef.get(), scope, definitionIndex, profileGraphs);
  }

  /** Records an endpoint as failed (negative cache) and notifies once per failure window. */
  private void fail(String key, MessageType type, String message) {
    if (markFailed(key)) {
      notify(type, message);
    }
  }

  /**
   * Records {@code key} as failed until {@link #failureTtl} elapses.
   *
   * @return {@code true} if this opens a fresh failure window (no live entry was present), so the
   *     caller should notify; {@code false} if a still-valid failure was already recorded.
   */
  private boolean markFailed(String key) {
    long expiry = System.nanoTime() + failureTtl.toNanos();
    Long prev = failedEndpoints.put(key, expiry);
    return prev == null || prev - System.nanoTime() <= 0;
  }

  /**
   * Returns whether {@code key}'s last failure is still within {@link #failureTtl}. An expired
   * entry is evicted so the next {@code resolveSchema} retries the load.
   */
  private boolean isFailed(String key) {
    Long expiry = failedEndpoints.get(key);
    if (expiry == null) {
      return false;
    }
    if (expiry - System.nanoTime() > 0) {
      return true;
    }
    failedEndpoints.remove(key, expiry);
    return false;
  }

  void shutdown() {
    executor.shutdown();
    endpointExecutor.shutdown();
    try {
      if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
        executor.shutdownNow();
      }
      if (!endpointExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
        endpointExecutor.shutdownNow();
      }
    } catch (InterruptedException e) {
      executor.shutdownNow();
      endpointExecutor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }

  // ---- Private ---------------------------------------------------------------------------

  private void loadSync(Path root) {
    // Endpoint schemas and per-config schemas are cached for the session; drop them on reload so
    // a strictness change propagates and any transient load failures get retried. RDFArchitect
    // loads still running were started for the config as it was, and must not land afterwards —
    // and nor may this one once a connection change or a later reload has superseded it.
    final long generation = forgetRdfArchitectSchemas();
    endpointCache.clear();
    failedEndpoints.clear();
    workspaceSchemaCache.clear();
    rdfArchitectRefCache.clear();

    Optional<Path> configFile = ConfigLoader.discoverFile(root);
    primaryConfigKey = configFile.map(Path::toString).orElse(null);
    try {
      CimvocabcheckConfig config =
          configFile.isPresent() ? ConfigLoader.load(configFile.get()) : null;
      WorkspaceSchema primary =
          config != null ? buildSchemaForConfig(configFile.get(), config) : noSchemaWorkspace();
      boolean fromRdfArchitect = config != null && namesRdfArchitect(config);
      if (!ifCurrent(generation, () -> publishPrimary(primary, fromRdfArchitect))) {
        return;
      }

      // Without a schema from RDFArchitect, the load has already said why.
      if (primary.api() == null && !fromRdfArchitect) {
        LOG.info(
            "No schema configured under {} — syntax-only unless a # [endpoint=...] is used", root);
        notify(
            MessageType.Info,
            "CIMVocabCheck: no schema configured — checking SPARQL/SHACL syntax only. Add"
                + " \"schemas\" to opencgmes.jsonc, or a \"# [endpoint=...]\" directive, for"
                + " schema-based validation.");
      } else if (primary.api() != null) {
        LOG.info(
            "Schema loaded successfully from {} (strictness: {})",
            configFile.get(),
            primary.level());
        notify(MessageType.Info, "CIMVocabCheck: schema loaded successfully.");
      }
      fireOnLoaded();
    } catch (Exception e) {
      LOG.error("Failed to load schema: {}", e.getMessage(), e);
      notify(MessageType.Error, "CIMVocabCheck: schema load failed — " + e.getMessage());
      // Preserve the config's standard-vocabulary flag so the syntax-only fallback honours it.
      boolean checkStd = configFile.map(SchemaManager::readCheckStandardVocab).orElse(true);
      ifCurrent(generation, () -> publishPrimary(noSchemaWorkspace(checkStd), false));
    }
  }

  /**
   * Makes {@code primary} the schema of the workspace-root config.
   *
   * @param fromRdfArchitect whether it was read from RDFArchitect, and so belongs to the connection
   *     it was read through
   */
  private void publishPrimary(WorkspaceSchema primary, boolean fromRdfArchitect) {
    publishPrimary(primary);
    primaryFromRdfArchitect = fromRdfArchitect;
  }

  /** Makes {@code primary} the schema of the workspace-root config. */
  private void publishPrimary(WorkspaceSchema primary) {
    apiRef.set(primary.api());
    levelRef.set(primary.level());
    rulesRef.set(primary.rules());
    defRef.set(primary.definitionIndex());
    namedGraphRef.set(primary.namedGraphScope());
    checkStdVocabRef.set(primary.checkStandardVocab());
    profileGraphsRef.set(primary.profileGraphs());
  }

  /**
   * Builds a {@link WorkspaceSchema} from a discovered config file. When the config declares no
   * {@code schemas}/{@code schemasDirectory}, the result carries no schema (a syntax-only context);
   * there is no bundled default. Config-relative schema paths resolve against the config's
   * directory.
   */
  private WorkspaceSchema buildSchemaForConfig(Path configFile, CimvocabcheckConfig config)
      throws Exception {
    Path base = configFile.toAbsolutePath().getParent();
    // A config that no longer names RDFArchitect must stop being polled for edits; only
    // buildSchemaFromRdfArchitect re-arms the entry, so dropping it here is what bounds that.
    liveSources.remove(configLiveKey(configFile));
    if (namesRdfArchitect(config)) {
      return buildSchemaFromRdfArchitect(config, configFile, false);
    }
    Optional<SchemaLoader.SchemaAndSources> loaded = SchemaLoader.loadWithSources(config, base);
    if (loaded.isEmpty()) {
      // Config present but no schemas declared → syntax-only (unless documents use an endpoint).
      return new WorkspaceSchema(
          null,
          parseLevel(config),
          parseRules(config),
          null,
          Map.of(),
          config.checkStandardVocabulary());
    }
    return assemble(config, loaded.get());
  }

  /**
   * Builds a {@link WorkspaceSchema} from the profiles held in an RDFArchitect instance ({@code
   * "rdfArchitect"} in the config) instead of from schema files, so a workspace validates against
   * the model as it is curated there.
   *
   * <p>This is a network load on the schema-loading thread, like the primary file load. A bare
   * workspace name is read from the connected RDFArchitect window (see {@link
   * #connectRdfArchitect}), so the configuration validates against the model as it is being edited;
   * connecting or disconnecting rebuilds it. There is no definition index — the terms have no
   * backing source file to jump to.
   */
  private WorkspaceSchema buildSchemaFromRdfArchitect(
      CimvocabcheckConfig config, Path configFile, boolean quietLoad) {
    return readSchemaFromRdfArchitect(config, configFile, quietLoad)
        .orElseGet(() -> noSchemaWorkspace(config.checkStandardVocabulary()));
  }

  /**
   * {@link #buildSchemaFromRdfArchitect}, telling an instance that did not answer — empty — apart
   * from one that answered it holds no schema, which is a workspace without one.
   */
  private Optional<WorkspaceSchema> readSchemaFromRdfArchitect(
      CimvocabcheckConfig config, Path configFile, boolean quietLoad) {
    // Read before the connection, so that a change in between drops this load rather than letting
    // it publish under the new connection.
    long generation = rdfArchitectGeneration.get();
    RdfArchitectConnection connection = rdfArchitect.get();
    RdfArchitectSource source = resolveRdfArchitectSource(config, connection);
    if (source == null) {
      return Optional.of(noSchemaWorkspace(config.checkStandardVocabulary()));
    }
    String stamp = liveStampOf(source, connection);
    EndpointSchema es = loadFromRdfArchitect(source, connection, configFile, quietLoad, generation);
    if (es == null) {
      return Optional.empty();
    }
    // Watched whether or not it holds a schema yet: a profile imported into an empty workspace is
    // an
    // edit like any other, and must not wait for a reload to be noticed.
    ifCurrent(
        generation,
        () ->
            rememberLiveSource(
                configLiveKey(configFile),
                source,
                connection,
                stamp,
                () -> refreshConfigSchemaAsync(configFile)));
    if (!es.hasSchema()) {
      if (!quietLoad) {
        notify(
            MessageType.Warning,
            "CIMVocabCheck: RDFArchitect "
                + source.describe()
                + " "
                + describeNoSchema(es)
                + " — validating SPARQL syntax only.");
      }
      return Optional.of(noSchemaWorkspace(config.checkStandardVocabulary()));
    }
    reportRdfArchitectLoaded(source, es, quietLoad);
    return Optional.of(assembleFromEndpoint(config, es));
  }

  /**
   * The RDFArchitect source the config names, or {@code null} — after warning the user — when it
   * cannot be resolved.
   */
  private RdfArchitectSource resolveRdfArchitectSource(
      CimvocabcheckConfig config, RdfArchitectConnection connection) {
    try {
      return RdfArchitectSource.parse(
          config.rdfArchitect(), connection == null ? null : connection.url());
    } catch (IllegalArgumentException e) {
      // Typically: the config names a workspace but no editor has connected a window yet. Say so
      // instead of silently validating against nothing.
      notify(MessageType.Warning, "CIMVocabCheck: " + e.getMessage());
      return null;
    }
  }

  /**
   * Loads the schema from {@code source}, or returns {@code null} after recording the failure when
   * the instance does not answer.
   */
  private EndpointSchema loadFromRdfArchitect(
      RdfArchitectSource source,
      RdfArchitectConnection connection,
      Path configFile,
      boolean quietLoad,
      long generation) {
    try {
      return fetchRdfArchitect(source, connection);
    } catch (RuntimeException e) {
      // An instance that is momentarily unreachable must not take the rest of the config down
      // with it, and must not stay down once it comes back — see retryRdfArchitectIfDue.
      LOG.warn(
          "Failed to load the schema from RDFArchitect {}: {}", source.describe(), e.getMessage());
      String message =
          "CIMVocabCheck: could not load the schema from RDFArchitect "
              + source.describe()
              + " — "
              + e.getMessage()
              + " — validating SPARQL syntax only until it answers again.";
      String liveKey = configLiveKey(configFile);
      AtomicBoolean fresh = new AtomicBoolean();
      ifCurrent(
          generation,
          () -> {
            liveSources.remove(liveKey);
            fresh.set(markFailed(liveKey));
          });
      if (fresh.get() && !quietLoad) {
        notify(MessageType.Error, message);
      }
      return null;
    }
  }

  private void reportRdfArchitectLoaded(
      RdfArchitectSource source, EndpointSchema es, boolean quietLoad) {
    LOG.info(
        "Loaded schema from RDFArchitect {} ({} schema graph(s))",
        source.describe(),
        es.schemaGraphNames().size());
    if (!quietLoad) {
      notify(
          MessageType.Info,
          "CIMVocabCheck: schema loaded from RDFArchitect "
              + source.describe()
              + " — "
              + es.schemaGraphNames().size()
              + " schema graph(s).");
    }
  }

  /**
   * {@link #assemble} for a schema read over the network: no definition index, and the endpoint's
   * own named-graph scope unless the config overrides it.
   */
  private WorkspaceSchema assembleFromEndpoint(CimvocabcheckConfig config, EndpointSchema es) {
    var prefixes =
        config.prefixes() != null
            ? config.prefixes()
            : DefaultPrefixes.withDetectedCimPrefix(DefaultPrefixes.BUILT_IN, es.index());
    boolean checkStd = config.checkStandardVocabulary();
    var scope =
        config.hasNamedGraphs()
            ? SparqlValidationApi.buildNamedGraphScope(
                config.namedGraphs(), es.index(), msg -> LOG.warn("{}", msg))
            : es.namedGraphScope();
    return new WorkspaceSchema(
        new SparqlValidationApi(es.index(), prefixes, checkStd),
        parseLevel(config),
        parseRules(config),
        null,
        scope,
        checkStd,
        es.profileGraphs());
  }

  /**
   * Assembles the API, strictness, definition index, and named-graph scope from a config + schema.
   */
  private WorkspaceSchema assemble(
      CimvocabcheckConfig config, SchemaLoader.SchemaAndSources loaded) {
    var prefixes =
        config.prefixes() != null
            ? config.prefixes()
            : DefaultPrefixes.withDetectedCimPrefix(DefaultPrefixes.BUILT_IN, loaded.index());
    boolean checkStd = config.checkStandardVocabulary();
    var api = new SparqlValidationApi(loaded.index(), prefixes, checkStd);
    var level = parseLevel(config);
    var defIndex = DefinitionIndex.build(loaded.index(), loaded.sourcePaths());
    var scope =
        SparqlValidationApi.buildNamedGraphScope(
            config.namedGraphs(), loaded.index(), msg -> LOG.warn("{}", msg));
    if (!loaded.skippedFiles().isEmpty()) {
      notify(
          MessageType.Warning,
          "CIMVocabCheck: schema loaded with warnings — "
              + loaded.skippedFiles().size()
              + " file(s) could not be parsed and were skipped:\n"
              + String.join("\n", loaded.skippedFiles()));
    }
    return new WorkspaceSchema(api, level, parseRules(config), defIndex, scope, checkStd);
  }

  /** Runs every registered on-loaded callback (typically: revalidate all open documents). */
  private void fireOnLoaded() {
    for (Runnable cb : onLoadedCallbacks) {
      try {
        cb.run();
      } catch (Exception cbEx) {
        LOG.error("On-loaded callback failed: {}", cbEx.getMessage(), cbEx);
      }
    }
  }

  private static StrictnessLevel parseLevel(CimvocabcheckConfig config) {
    try {
      return StrictnessLevel.parse(config.strictness());
    } catch (IllegalArgumentException e) {
      LOG.warn(
          "Invalid strictness '{}' in config, using DEFAULT: {}",
          config.strictness(),
          e.getMessage());
      return StrictnessLevel.DEFAULT;
    }
  }

  /** Parses the config's per-check severity overrides; a bad entry disables all of them. */
  private static RuleSeverities parseRules(CimvocabcheckConfig config) {
    try {
      return config.ruleSeverities();
    } catch (IllegalArgumentException e) {
      LOG.warn("Invalid 'rules' entry in config, ignoring all rule overrides: {}", e.getMessage());
      return RuleSeverities.NONE;
    }
  }

  private void notify(MessageType type, String message) {
    LanguageClient c = client.get();
    if (c != null) {
      c.showMessage(new MessageParams(type, message));
    }
  }
}
