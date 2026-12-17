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

package de.soptim.opencgmes.cimvocabcheck.cli;

import de.soptim.opencgmes.cimvocabcheck.cli.output.CodeQualityFormatter;
import de.soptim.opencgmes.cimvocabcheck.cli.output.FileResult;
import de.soptim.opencgmes.cimvocabcheck.cli.output.Format;
import de.soptim.opencgmes.cimvocabcheck.cli.output.JsonFormatter;
import de.soptim.opencgmes.cimvocabcheck.cli.output.SarifFormatter;
import de.soptim.opencgmes.cimvocabcheck.cli.output.TextFormatter;
import de.soptim.opencgmes.cimvocabcheck.cli.schema.SchemaLoader;
import de.soptim.opencgmes.cimvocabcheck.core.DefaultPrefixes;
import de.soptim.opencgmes.cimvocabcheck.core.RuleSeverities;
import de.soptim.opencgmes.cimvocabcheck.core.SourceLocator;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationAnnotation;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationApi;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationCode;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationResult;
import de.soptim.opencgmes.cimvocabcheck.core.SparqlValidationSeverity;
import de.soptim.opencgmes.cimvocabcheck.core.StrictnessLevel;
import de.soptim.opencgmes.cimvocabcheck.core.VersionIri;
import de.soptim.opencgmes.cimvocabcheck.core.config.CimvocabcheckConfig;
import de.soptim.opencgmes.cimvocabcheck.core.config.ConfigLoader;
import de.soptim.opencgmes.cimvocabcheck.core.schema.EndpointSchema;
import de.soptim.opencgmes.cimvocabcheck.core.schema.EndpointSchemaLoader;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfArchitectSchemaLoader;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfArchitectSource;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfsSchemaIndex;
import de.soptim.opencgmes.cimvocabcheck.core.shacl.EmbeddedSourceMapper;
import de.soptim.opencgmes.cimvocabcheck.core.shacl.ShaclValidationResult;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.shared.PrefixMapping;
import picocli.CommandLine.Command;
import picocli.CommandLine.ExitCode;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * The {@code cimvocabcheck} command: validates one or more SPARQL query files against CIM/CGMES
 * schema profiles.
 *
 * <h2>Exit codes</h2>
 *
 * <ul>
 *   <li>0 — all queries are valid (no ERROR annotations)
 *   <li>1 — at least one query has ERROR annotations
 *   <li>2 — usage or configuration error
 * </ul>
 */
@Command(
    name = "cimvocabcheck",
    description = {
      "Validate SPARQL queries and SHACL shapes against CIM/CGMES schema profiles.",
      "",
      "Schema is loaded from a config file (auto-discovered or --config),",
      "or from explicit schema files passed with --schema.",
      "",
      "Exit codes: 0=valid  1=has errors  2=usage/config/internal error"
    },
    mixinStandardHelpOptions = true,
    versionProvider = ToolVersion.class,
    sortOptions = false,
    subcommands = {ExplainCommand.class, InitCommand.class})
public class ValidateCommand implements Callable<Integer> {

  // ---- Inputs -----------------------------------------------------------------------------

  @Parameters(
      paramLabel = "<file>",
      arity = "0..*",
      description = "SPARQL query file(s) to validate. Use '-' to read from stdin.")
  private List<String> inputs = List.of();

  // ---- Schema options ---------------------------------------------------------------------

  @Option(
      names = {"-c", "--config"},
      paramLabel = "<file>",
      description = "Config file (default: auto-discovers opencgmes.jsonc upward from CWD).")
  private Path configFile;

  @Option(
      names = {"-s", "--schema"},
      paramLabel = "<path>",
      description =
          "Schema RDFS file(s), or a directory of them (.rdf/.ttl/.owl). "
              + "Repeatable. Alternative to --config.")
  private List<Path> schemaFiles = List.of();

  @Option(
      names = {"-e", "--endpoint"},
      paramLabel = "<url>",
      description =
          "SPARQL 1.1 endpoint hosting the CGMES schema and data. The schema is "
              + "loaded from it and named graphs are auto-mapped to profiles. "
              + "Alternative to --config / --schema.")
  private String endpoint;

  @Option(
      names = {"--strict-endpoint"},
      description =
          "Fail (exit 2) when an --endpoint exposes no CIM schema graphs, "
              + "instead of warning and falling back to a syntax-only check.")
  private boolean strictEndpoint;

  // ---- Scope options -----------------------------------------------------------------------

  @Option(
      names = {"-p", "--profile"},
      paramLabel = "<iri>",
      description =
          "Restrict to this profile IRI. Repeatable. "
              + "Ignored when the config file contains namedGraphs.")
  private List<String> profiles = List.of();

  // ---- Output options ---------------------------------------------------------------------

  @Option(
      names = {"-f", "--format"},
      paramLabel = "<format>",
      description =
          "Output format: text (default), json, codequality (GitLab Code Quality) or sarif.",
      defaultValue = "text")
  private String formatName;

  @Option(
      names = {"-v", "--verbose"},
      description = "Also report WARN and INFO annotations (default: ERROR only).")
  private boolean verbose;

  @Option(
      names = {"--strictness"},
      paramLabel = "<level>",
      description =
          "Validation strictness: permissive, default, strict, or pedantic. "
              + "Overrides the 'strictness' field in opencgmes.jsonc. "
              + "strict promotes WARN to ERROR; pedantic also promotes INFO to ERROR; "
              + "permissive suppresses everything except unknown-term and syntax errors.")
  private String strictnessValue;

  // ---- Entry point ------------------------------------------------------------------------

  @Override
  public Integer call() {
    // With the 'explain' subcommand present, the positional <file> args are optional so that
    // 'cimvocabcheck explain ...' parses. When this (validate) command runs with no files, there is
    // nothing to do — show usage rather than silently succeeding.
    if (inputs.isEmpty()) {
      System.err.println(
          "Error: no input file(s) given. Pass SPARQL file(s) to validate, "
              + "or use the 'explain' subcommand. See --help.");
      return ExitCode.USAGE;
    }
    try {
      Format format = parseFormat();
      requireValidStrictnessFlag(); // fail fast on a bad flag before loading anything

      SchemaContext schema = resolveSchema();
      SeverityPolicy severities =
          new SeverityPolicy(resolveStrictness(schema.config()), resolveRules(schema.config()));
      Map<Node, Collection<VersionIri>> namedGraphScope = buildNamedGraphScope(schema);
      SparqlValidationApi api = buildApi(schema);

      List<FileResult> results = validateInputs(schema, api, namedGraphScope, severities);
      writeResults(format, results);

      // Exit code: 1 if any file is invalid, otherwise 0.
      return results.stream().anyMatch(r -> !r.valid()) ? 1 : ExitCode.OK;
    } catch (AbortException e) {
      return e.code;
    }
  }

  // ---- Phases of call() -------------------------------------------------------------------

  /**
   * Schema source resolved for a run: the index (null in syntax-only mode), the config it came from
   * (if any), and any endpoint-derived named-graph scope.
   */
  private record SchemaContext(
      RdfsSchemaIndex index,
      CimvocabcheckConfig config,
      Map<Node, Collection<VersionIri>> endpointScope,
      boolean syntaxOnly) {

    static SchemaContext syntaxOnly(CimvocabcheckConfig config) {
      return new SchemaContext(null, config, null, true);
    }
  }

  private Format parseFormat() {
    try {
      return Format.parse(formatName);
    } catch (IllegalArgumentException e) {
      throw abortUsage(e.getMessage());
    }
  }

  /** Validates the {@code --strictness} flag early so config-load errors don't hide a bad flag. */
  private void requireValidStrictnessFlag() {
    if (strictnessValue == null) {
      return;
    }
    try {
      StrictnessLevel.parse(strictnessValue);
    } catch (IllegalArgumentException e) {
      throw abortUsage(e.getMessage());
    }
  }

  /**
   * Loads the schema. From a SPARQL endpoint (with auto graph→profile mapping) when {@code
   * --endpoint} is given, otherwise from explicit schema files or a config file. There is no
   * bundled default schema, so an absent/empty source switches to syntax-only mode.
   */
  private SchemaContext resolveSchema() {
    return endpoint != null ? resolveSchemaFromEndpoint() : resolveSchemaFromFilesOrConfig();
  }

  private SchemaContext resolveSchemaFromEndpoint() {
    if (!schemaFiles.isEmpty() || configFile != null) {
      throw abortUsage("--endpoint cannot be combined with --schema or --config.");
    }
    EndpointSchema es;
    try {
      es = EndpointSchemaLoader.loadFromEndpoint(endpoint, Duration.ofSeconds(30));
    } catch (RuntimeException e) {
      throw abortUsage("failed to load schema from endpoint " + endpoint + " — " + e.getMessage());
    }
    if (!es.hasSchema()) {
      String msg = describeNoSchema("endpoint " + endpoint, es);
      if (strictEndpoint) {
        throw abortUsage(msg + " (--strict-endpoint).");
      }
      System.err.println("Warning: " + msg + " — validating SPARQL syntax only.");
      return SchemaContext.syntaxOnly(null);
    }
    System.err.println(
        "Info: endpoint schema loaded — "
            + es.instanceGraphsMapped()
            + " instance graph(s) auto-mapped to profiles, "
            + es.schemaGraphNames().size()
            + " schema graph(s) detected.");
    if (!es.unmatchedGraphs().isEmpty()) {
      System.err.println(
          "Warning: could not auto-detect a CGMES profile for "
              + es.unmatchedGraphs().size()
              + " named graph(s); their terms will be reported as unknown.");
    }
    return new SchemaContext(es.index(), null, es.namedGraphScope(), false);
  }

  /**
   * Describes why an endpoint yielded no schema, distinguishing "no schema-like graphs at all" from
   * "schema graphs were found but none resolved to a registered CIM profile" (most commonly an
   * unrecognized {@code cim} namespace — see the {@code cimNamespaces} setting in {@code
   * opencgmes.jsonc}).
   */
  private static String describeNoSchema(String source, EndpointSchema es) {
    if (es.schemaGraphNames().isEmpty()) {
      return source + " exposes no CIM schema graphs";
    }
    return source
        + " exposes "
        + es.schemaGraphNames().size()
        + " schema graph(s), but none resolved to a registered CIM profile"
        + (es.unresolvedReason() != null ? " — " + es.unresolvedReason() : "");
  }

  private SchemaContext resolveSchemaFromFilesOrConfig() {
    try {
      if (!schemaFiles.isEmpty()) {
        return new SchemaContext(SchemaLoader.load(schemaFiles), null, null, false);
      }
      // Explicit --config, else an auto-discovered opencgmes.jsonc. There is no bundled default
      // schema: a config without schemas (or no config at all) means syntax-only.
      LocatedConfig located = LocatedConfig.of(configFile);
      CimvocabcheckConfig config = located.config();
      if (config != null && config.rdfArchitect() != null && !config.rdfArchitect().isBlank()) {
        return resolveSchemaFromRdfArchitect(config);
      }
      RdfsSchemaIndex index =
          (config == null) ? null : SchemaLoader.load(config, located.base()).orElse(null);
      if (index == null) {
        System.err.println(
            "Info: no schema configured — checking syntax only. Use "
                + "--schema/--config (or --endpoint) for schema-based validation.");
        return SchemaContext.syntaxOnly(config);
      }
      return new SchemaContext(index, config, null, false);
    } catch (ConfigLoader.ConfigException | SchemaLoader.SchemaLoadException e) {
      throw abortUsage(e.getMessage());
    }
  }

  /**
   * Loads the schema from the RDFArchitect instance the config names ({@code "rdfArchitect"}), so a
   * pipeline can validate against the model as it is curated there. Honours {@code
   * --strict-endpoint} the same way an endpoint schema does: an instance that holds no CIM profiles
   * is a warning by default and a hard failure under the flag.
   */
  private SchemaContext resolveSchemaFromRdfArchitect(CimvocabcheckConfig config) {
    RdfArchitectSource source;
    EndpointSchema es;
    try {
      source = RdfArchitectSource.parse(config.rdfArchitect());
    } catch (IllegalArgumentException e) {
      if (config.rdfArchitect().contains("://")) {
        // A link that does not parse, or names neither a workspace nor a snapshot: the parser says
        // which, and the advice below, which is about bare names, would not apply.
        throw abortUsage("rdfArchitect: " + e.getMessage());
      }
      // A bare workspace name is readable only through the session of an open RDFArchitect window,
      // which is something an editor has and a pipeline never will. Saying "open the view" here
      // would be advice this command cannot follow.
      throw abortUsage(
          "\""
              + config.rdfArchitect()
              + "\" names a workspace of an RDFArchitect session, and the CLI has no session to"
              + " look in. Configure a link instead: a snapshot link from RDFArchitect's Share"
              + " dialog (immutable, which is what a pipeline wants), or an instance URL such as"
              + " http://localhost:3000/?workspace="
              + config.rdfArchitect()
              + " for a workspace every session starts with (an instance backed by Fuseki).");
    }
    try {
      es = RdfArchitectSchemaLoader.load(source, Duration.ofSeconds(30));
    } catch (RuntimeException e) {
      throw abortUsage(
          "failed to load schema from RDFArchitect "
              + config.rdfArchitect()
              + " — "
              + e.getMessage());
    }
    if (!es.hasSchema()) {
      String msg = describeNoSchema("RDFArchitect " + source.describe(), es);
      if (strictEndpoint) {
        throw abortUsage(msg + " (--strict-endpoint).");
      }
      System.err.println("Warning: " + msg + " — validating SPARQL syntax only.");
      return SchemaContext.syntaxOnly(config);
    }
    System.err.println(
        "Info: schema loaded from RDFArchitect "
            + source.describe()
            + " — "
            + es.schemaGraphNames().size()
            + " schema graph(s) detected.");
    // A config that maps graphs to profiles itself means it, so that mapping wins over what was
    // auto-detected — the precedence the language server applies to the same config, and the
    // reason a pipeline and an editor agree on what a query says.
    return new SchemaContext(
        es.index(), config, config.hasNamedGraphs() ? null : es.namedGraphScope(), false);
  }

  /** Resolves the config's per-check severity overrides. */
  private RuleSeverities resolveRules(CimvocabcheckConfig config) {
    try {
      return config == null ? RuleSeverities.NONE : config.ruleSeverities();
    } catch (IllegalArgumentException e) {
      throw abortUsage(e.getMessage());
    }
  }

  /** Resolves the effective strictness: CLI flag → config file → {@code "default"}. */
  private StrictnessLevel resolveStrictness(CimvocabcheckConfig config) {
    String levelStr =
        strictnessValue != null
            ? strictnessValue
            : config != null && config.strictness() != null ? config.strictness() : "default";
    try {
      return StrictnessLevel.parse(levelStr);
    } catch (IllegalArgumentException e) {
      throw abortUsage(e.getMessage());
    }
  }

  /**
   * Builds the named-graph scope: auto-detected from the endpoint, or from the config's {@code
   * namedGraphs}. In syntax-only mode there is no index, so the scope is empty.
   */
  private Map<Node, Collection<VersionIri>> buildNamedGraphScope(SchemaContext schema) {
    if (schema.endpointScope() != null) {
      return schema.endpointScope();
    }
    if (schema.index() == null) {
      return Map.of();
    }
    return SparqlValidationApi.buildNamedGraphScope(
        schema.config() == null ? Map.of() : schema.config().namedGraphs(),
        schema.index(),
        msg -> System.err.println("Warning: " + msg));
  }

  /** Builds the validation API, or {@code null} in syntax-only mode (no schema source). */
  private SparqlValidationApi buildApi(SchemaContext schema) {
    if (schema.syntaxOnly()) {
      return null;
    }
    CimvocabcheckConfig config = schema.config();
    var prefixes =
        (config != null && config.prefixes() != null)
            ? config.prefixes()
            : DefaultPrefixes.withDetectedCimPrefix(DefaultPrefixes.BUILT_IN, schema.index());
    boolean checkStdVocab = config == null || config.checkStandardVocabulary();
    return new SparqlValidationApi(schema.index(), prefixes, checkStdVocab);
  }

  private List<FileResult> validateInputs(
      SchemaContext schema,
      SparqlValidationApi api,
      Map<Node, Collection<VersionIri>> namedGraphScope,
      SeverityPolicy severities) {

    var results = new ArrayList<FileResult>();
    String stdinText = null;
    for (String input : inputs) {
      String source = input.equals("-") ? "<stdin>" : input;
      String text;
      try {
        if ("-".equals(input)) {
          if (stdinText == null) {
            stdinText = readStdin();
          }
          text = stdinText;
        } else {
          text = readInput(input);
        }
      } catch (IOException e) {
        results.add(unreadable(source, e));
        continue;
      }
      String read = text;
      results.add(
          guarded(
              source,
              () ->
                  inSourceOrder(
                      validateOne(schema, api, namedGraphScope, severities, input, source, read))));
    }
    return results;
  }

  /**
   * Runs one input's validation, turning a crash into an {@code ENGINE_FAILURE} result for that
   * input. The bindings pass a whole batch to one call, so an input that trips a bug must not cost
   * every other input its result. stderr names the input and carries the stack trace, so the bug
   * can be reported with the file that caused it.
   */
  @SuppressWarnings("PMD.AvoidCatchingGenericException")
  static FileResult guarded(String source, Supplier<FileResult> validation) {
    try {
      return validation.get();
    } catch (RuntimeException | StackOverflowError e) {
      System.err.println("Error: internal failure while validating " + source + ": " + e);
      e.printStackTrace(System.err);
      return notValidated(
          source,
          SparqlValidationCode.ENGINE_FAILURE,
          "Internal error while validating this input: "
              + e
              + ". This is a bug in CIMVocabCheck; please report it.");
    }
  }

  /**
   * Findings by position, then code, term and message — fully determined by the input. Checks emit
   * in their own order, which for shapes follows a graph's per-run blank-node iteration; the
   * reports tell repeated findings apart by their position in this list, so it must not vary.
   */
  private static final Comparator<SparqlValidationAnnotation> SOURCE_ORDER =
      Comparator.comparing(
              SparqlValidationAnnotation::line, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparing(
              SparqlValidationAnnotation::column, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparing(a -> a.code().name())
          .thenComparing(a -> a.term() == null ? "" : a.term().toString())
          .thenComparing(SparqlValidationAnnotation::message);

  private static FileResult inSourceOrder(FileResult r) {
    return new FileResult(
        r.source(), r.valid(), r.annotations().stream().sorted(SOURCE_ORDER).toList());
  }

  private static FileResult unreadable(String source, IOException e) {
    String reason =
        e instanceof NoSuchFileException ? "no such file" : String.valueOf(e.getMessage());
    return notValidated(
        source, SparqlValidationCode.UNREADABLE_INPUT, "Cannot read input: " + reason);
  }

  /**
   * The result for an input that was not validated. Not subject to the severity policy: a file that
   * was never checked must not pass a gate because a strictness level hides its findings.
   */
  private static FileResult notValidated(String source, SparqlValidationCode code, String message) {
    var annotation =
        new SparqlValidationAnnotation(
            SparqlValidationSeverity.ERROR, null, null, message, code, null, null, null, null);
    return new FileResult(source, false, List.of(annotation));
  }

  private FileResult validateOne(
      SchemaContext schema,
      SparqlValidationApi api,
      Map<Node, Collection<VersionIri>> namedGraphScope,
      SeverityPolicy severities,
      String input,
      String source,
      String text) {

    if (schema.syntaxOnly()) {
      boolean checkStdVocab = schema.config() == null || schema.config().checkStandardVocabulary();
      return applySeverities(
          validateSyntaxOnly(source, text, isTurtleFile(input), checkStdVocab), severities);
    }
    if (isTurtleFile(input)) {
      return applySeverities(validateShaclInput(api, source, text), severities);
    }
    SparqlValidationResult r = validateSparql(api, text, namedGraphScope);
    List<SparqlValidationAnnotation> effective = severities.apply(r.annotations());
    boolean valid =
        effective.stream().noneMatch(a -> a.severity() == SparqlValidationSeverity.ERROR);
    return new FileResult(source, valid, effective);
  }

  /** The effective severity policy for this run: per-check overrides plus the strictness level. */
  private record SeverityPolicy(StrictnessLevel strictness, RuleSeverities rules) {
    List<SparqlValidationAnnotation> apply(List<SparqlValidationAnnotation> annotations) {
      return rules.apply(annotations, strictness);
    }
  }

  private void writeResults(Format format, List<FileResult> results) {
    var writer = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
    switch (format) {
      case TEXT -> new TextFormatter(writer, verbose).write(results);
      case JSON -> new JsonFormatter(writer, verbose).write(results);
      case CODEQUALITY -> new CodeQualityFormatter(writer, verbose).write(results);
      case SARIF -> new SarifFormatter(writer, verbose).write(results);
      default -> throw new IllegalStateException("Unexpected output format: " + format);
    }
    writer.flush();

    // Machine-readable reports (json/codequality) are usually redirected to a file, leaving the
    // CI job log empty — print a one-line human summary to stderr so the log still shows the
    // outcome.
    if (format != Format.TEXT) {
      long errors = results.stream().mapToLong(FileResult::errorCount).sum();
      long warnings = results.stream().mapToLong(FileResult::warnCount).sum();
      long invalid = results.stream().filter(r -> !r.valid()).count();
      System.err.printf(
          "cimvocabcheck: %d file(s), %d invalid, %d error(s), %d warning(s)%n",
          results.size(), invalid, errors, warnings);
    }
  }

  /** Prints {@code "Error: <message>"} and signals a usage-error early exit. */
  private static AbortException abortUsage(String message) {
    System.err.println("Error: " + message);
    return new AbortException(ExitCode.USAGE);
  }

  /** Unwinds {@link #call()} with a specific process exit code; the message is already printed. */
  private static final class AbortException extends RuntimeException {
    final int code;

    AbortException(int code) {
      super(null, null, false, false);
      this.code = code;
    }
  }

  // ---- Helpers ----------------------------------------------------------------------------

  private SparqlValidationResult validateSparql(
      SparqlValidationApi api,
      String queryText,
      Map<Node, Collection<VersionIri>> namedGraphScope) {

    if (!namedGraphScope.isEmpty()) {
      return api.validateSparql(queryText, namedGraphScope);
    }
    if (!profiles.isEmpty()) {
      var versionIris = profiles.stream().map(VersionIri::of).collect(Collectors.toList());
      return api.validateSparql(queryText, versionIris);
    }
    return api.validateSparql(queryText);
  }

  /**
   * Schema-independent syntax check, used when an {@code --endpoint} exposes no schema and {@code
   * --strict-endpoint} was not set: SPARQL files get a syntax check, Turtle/SHACL files get a
   * Turtle parse plus an embedded-SPARQL syntax check, so broken input still surfaces.
   */
  private static FileResult validateSyntaxOnly(
      String source, String text, boolean turtle, boolean checkStandardVocabulary) {
    if (!turtle) {
      SparqlValidationResult r = SparqlValidationApi.checkSyntaxOnly(text);
      boolean valid =
          r.annotations().stream().noneMatch(a -> a.severity() == SparqlValidationSeverity.ERROR);
      return new FileResult(source, valid, r.annotations());
    }
    Graph graph;
    try {
      graph = parseTurtleGraph(text);
    } catch (RuntimeException e) {
      return new FileResult(source, false, List.of(turtleParseError(e)));
    }
    ShaclValidationResult r =
        SparqlValidationApi.checkShaclSyntaxOnly(graph, checkStandardVocabulary);
    return new FileResult(
        source, r.isValid(), flattenShaclAnnotations(r, text, graph.getPrefixMapping()));
  }

  private FileResult validateShaclInput(SparqlValidationApi api, String source, String text) {
    Graph graph;
    try {
      graph = parseTurtleGraph(text);
    } catch (RuntimeException e) {
      return new FileResult(source, false, List.of(turtleParseError(e)));
    }

    ShaclValidationResult r;
    if (!profiles.isEmpty()) {
      var versionIris = profiles.stream().map(VersionIri::of).collect(Collectors.toList());
      r = api.validateShacl(graph, versionIris);
    } else {
      r = api.validateShacl(graph);
    }

    return new FileResult(
        source, r.isValid(), flattenShaclAnnotations(r, text, graph.getPrefixMapping()));
  }

  private static Graph parseTurtleGraph(String text) {
    var model = ModelFactory.createDefaultModel();
    RDFParser.fromString(text, Lang.TURTLE).parse(model);
    return model.getGraph();
  }

  private static SparqlValidationAnnotation turtleParseError(Exception e) {
    return new SparqlValidationAnnotation(
        SparqlValidationSeverity.ERROR,
        null,
        null,
        "Turtle/SHACL parse error: " + e.getMessage(),
        SparqlValidationCode.SYNTAX_ERROR,
        null,
        List.of(),
        List.of(),
        null);
  }

  /**
   * Flattens shape-structure and embedded-SPARQL annotations into a single list.
   *
   * <p>Shape-structure annotations come out of {@link
   * de.soptim.opencgmes.cimvocabcheck.core.shacl.ShaclShapeAnalyzer} with {@code null} line/column
   * (the analyzer sees only a Graph, not the source text). This method fills them in via {@link
   * SourceLocator} using the original Turtle source and its prefix mapping.
   *
   * <p>Embedded-SPARQL positions are relative to the embedded (rendered) query string; they are
   * mapped back to the Turtle source with {@link EmbeddedSourceMapper} so a finding in an embedded
   * {@code sh:select} points at the right line, and the message is prefixed with {@code [embedded
   * <kind>]} to make the origin unambiguous.
   */
  private static List<SparqlValidationAnnotation> flattenShaclAnnotations(
      ShaclValidationResult r, String turtleSource, PrefixMapping prefixes) {
    var annotations = new ArrayList<SparqlValidationAnnotation>();
    for (var a : r.shapeAnnotations()) {
      annotations.add(a.line() != null ? a : withLocation(a, turtleSource, prefixes));
    }
    for (var er : r.embeddedResults()) {
      String kind = er.embedded().kind().toString();
      for (var a : er.result().annotations()) {
        int[] pos = EmbeddedSourceMapper.toTurtlePosition(a, er.embedded(), turtleSource);
        annotations.add(
            a.withMessage("[embedded " + kind + "] " + a.message())
                .withPosition(pos[0] + 1, pos[1] + 1));
      }
    }
    return List.copyOf(annotations);
  }

  private static SparqlValidationAnnotation withLocation(
      SparqlValidationAnnotation a, String source, PrefixMapping prefixes) {
    if (a.term() == null) {
      return a;
    }
    var loc = SourceLocator.locateWithHint(source, a.term(), prefixes, a.locationHint());
    if (loc.line() == null) {
      return a;
    }
    return new SparqlValidationAnnotation(
        a.severity(),
        loc.line(),
        loc.column(),
        a.message(),
        a.code(),
        a.term(),
        a.selectedProfiles(),
        a.foundInOtherProfiles(),
        a.graph());
  }

  private static boolean isTurtleFile(String input) {
    if ("-".equals(input)) {
      return false;
    }
    String lower = input.toLowerCase(Locale.ROOT);
    return lower.endsWith(".ttl") || lower.endsWith(".shacl");
  }

  private static String readStdin() throws IOException {
    return new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
  }

  private static String readInput(String input) throws IOException {
    Path path;
    try {
      path = Path.of(input);
    } catch (InvalidPathException e) {
      // Typically a non-ASCII name under a POSIX/C locale, where the JVM cannot encode it.
      throw new IOException(
          e.getMessage()
              + " (the name cannot be represented in this platform's file name encoding; "
              + "running under a UTF-8 locale, e.g. LC_ALL=C.UTF-8, usually fixes this)",
          e);
    }
    return Files.readString(path, StandardCharsets.UTF_8);
  }

  private static FileResult applySeverities(FileResult r, SeverityPolicy severities) {
    List<SparqlValidationAnnotation> effective = severities.apply(r.annotations());
    boolean valid =
        effective.stream().noneMatch(a -> a.severity() == SparqlValidationSeverity.ERROR);
    return new FileResult(r.source(), valid, effective);
  }
}
