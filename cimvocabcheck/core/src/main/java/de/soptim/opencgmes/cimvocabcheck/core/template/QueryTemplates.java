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

package de.soptim.opencgmes.cimvocabcheck.core.template;

import de.soptim.opencgmes.cimvocabcheck.core.config.TemplatesConfig;
import de.soptim.opencgmes.cimvocabcheck.core.template.ExpansionBuilder.Frame;
import de.soptim.opencgmes.cimvocabcheck.core.template.ExpansionBuilder.Segment;
import de.soptim.opencgmes.cimvocabcheck.core.template.ExpansionBuilder.TemplateFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Expands SPARQL query templates: text assembled from reusable template files, with named-graph
 * placeholders resolved from the configuration.
 *
 * <p>Two directives are recognised anywhere in SPARQL code (not inside comments, string literals or
 * IRIs):
 *
 * <ul>
 *   <li>{@code {{include:<path>}}} is replaced by the content of the template file {@code <path>},
 *       resolved against the {@linkplain #root() template root}. Parameters rename the template's
 *       variables: {@code {{include:templates/RotatingMachine-Where.sparql|?subject=?machine}}}
 *       writes every {@code ?subject} of the template as {@code ?machine}; several parameters are
 *       separated by {@code |}. A value may also be an IRI, a prefixed name or a literal. Templates
 *       may include other templates; a variable a template does not rename keeps the binding of the
 *       template that includes it, so {@code ?subject} passes down an include chain unchanged.
 *   <li>{@code {{graph:<name>}}} is replaced by the graph mapped to {@code <name>} in {@code
 *       templates.graphs}: an absolute IRI is written as {@code <iri>}, a value that already is a
 *       SPARQL term ({@code <iri>}, {@code ?var}, {@code $var}) is written as is.
 * </ul>
 *
 * <p>Expansion never throws: a directive that cannot be expanded (a missing file, an unmapped
 * graph, an include cycle) becomes a {@link TemplateProblem} and expands to nothing (an include) or
 * a placeholder IRI (a graph), so the rest of the query can still be checked.
 */
public final class QueryTemplates {

  /** Includes nested deeper than this are reported instead of expanded. */
  static final int MAX_DEPTH = 32;

  /**
   * Includes beyond this number are reported instead of expanded: templates that include others
   * twice double the work with every level.
   */
  static final int MAX_INCLUDES = 10_000;

  /** Longest template file, and longest text that templates and graphs are inserted into. */
  static final int MAX_LENGTH = 5_000_000;

  private static final String TOO_MUCH_TEXT = "The templates expand to too much text";

  /** Namespace of the IRI an unmapped {@code {{graph:...}}} placeholder expands to. */
  static final String UNMAPPED_GRAPH = "urn:cimvocabcheck:unmapped-graph:";

  private static final String LITERAL =
      "\"(?:[^\"\\\\\\v]++|\\\\.)*+\"|'(?:[^'\\\\\\v]++|\\\\.)*+'";

  /** One {@code |} parameter; braces and {@code |} may only occur in its quoted literals. */
  private static final String PART =
      "\\|((?:[^{}|<\"'\\\\\\v]++|<(?:[^<>{}|\"\\s]*+>)?+|\\\\.|" + LITERAL + ")*+)";

  private static final Pattern PARAMETERS = Pattern.compile(PART);

  private static final Pattern DIRECTIVE =
      Pattern.compile("\\{\\{\\s*(include|graph)\\s*:([^{}|\\r\\n]*+(?:" + PART + ")*+)\\}\\}");

  private static final Pattern PARAMETER = Pattern.compile("[?$]([\\p{L}\\p{N}_]+)\\s*=\\s*(.+)");

  private static final Pattern VARIABLE = Pattern.compile("[?$]([\\p{L}\\p{N}_]+)");

  /** Whitespace or a comment between the tokens of a declaration. */
  private static final String GAP = "(?:\\s++|#[^\\n]*+\\n)";

  private static final Pattern PROLOGUE =
      Pattern.compile(
          "(?:PREFIX" + GAP + "++[^\\s:]*:" + GAP + "*+<[^>\\s]*>|BASE" + GAP + "*+<[^>\\s]*>)",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern WORD = Pattern.compile("[A-Za-z]+");

  /** Keywords that start a complete SPARQL query or update operation. */
  private static final Set<String> QUERY_FORMS =
      Set.of(
          "SELECT",
          "CONSTRUCT",
          "ASK",
          "DESCRIBE",
          "INSERT",
          "DELETE",
          "LOAD",
          "CLEAR",
          "DROP",
          "CREATE",
          "ADD",
          "MOVE",
          "COPY",
          "WITH");

  private final Path root;
  private final Map<String, String> graphs;
  private final boolean configured;

  /**
   * Creates an expander.
   *
   * @param root the folder include paths resolve against; {@code null} when there is none (an
   *     unsaved document without a config), which makes every include a problem.
   * @param graphs graph placeholder name → graph IRI (or SPARQL term).
   * @param configured whether the templates come from a {@code "templates"} config block, which
   *     enables {@linkplain #expandTemplateFile fragment validation}.
   */
  public QueryTemplates(Path root, Map<String, String> graphs, boolean configured) {
    this.root = root;
    this.graphs = Map.copyOf(Objects.requireNonNull(graphs, "graphs"));
    this.configured = configured;
  }

  /**
   * The templates for documents governed by a config file in {@code configDir}: the root resolves
   * against {@code configDir} (it is {@code configDir} itself when {@code config} or its root is
   * absent).
   *
   * @param config the {@code "templates"} block, or {@code null} when the config has none.
   * @param configDir the config file's folder; {@code null} leaves the templates without a root.
   * @throws InvalidPathException if the configured root is not a valid path
   */
  public static QueryTemplates fromConfig(TemplatesConfig config, Path configDir) {
    if (config == null) {
      return new QueryTemplates(configDir, Map.of(), false);
    }
    Path root = configDir;
    if (configDir != null && config.root() != null && !config.root().isBlank()) {
      root = configDir.resolve(config.root().trim()).normalize();
    }
    return new QueryTemplates(root, config.graphs(), true);
  }

  /** The folder include paths resolve against, or {@code null} when there is none. */
  public Path root() {
    return root;
  }

  /** Graph placeholder name → graph IRI (or SPARQL term). */
  public Map<String, String> graphs() {
    return graphs;
  }

  /** Whether these templates come from a {@code "templates"} block of the config. */
  public boolean configured() {
    return configured;
  }

  /** Whether {@code text} contains a template directive outside comments, strings and IRIs. */
  public static boolean containsDirective(String text) {
    if (text == null || !text.contains("{{")) {
      return false;
    }
    Matcher m = DIRECTIVE.matcher(text);
    int i = 0;
    while (i < text.length()) {
      int skipped = skipLiteral(text, i);
      if (skipped > i) {
        i = skipped;
      } else if (text.startsWith("{{", i) && m.region(i, text.length()).lookingAt()) {
        return true;
      } else {
        i++;
      }
    }
    return false;
  }

  /** Expands the directives of {@code text}; a text without any is returned as is. */
  public TemplateExpansion expand(String text) {
    Objects.requireNonNull(text, "text");
    if (!containsDirective(text)) {
      return TemplateExpansion.unchanged(text);
    }
    Expander expander = new Expander();
    expander.expandInto(text, Frame.DOCUMENT, Map.of(), List.of());
    Segment overflow = expander.out.overflow();
    if (overflow != null) {
      expander.problems.add(
          new TemplateProblem(overflow.docStart(), overflow.docEnd(), TOO_MUCH_TEXT));
    }
    return new TemplateExpansion(text, expander.out, expander.problems, true, false);
  }

  /**
   * Expands a template file for validation on its own. A template is often a fragment — a few
   * triple patterns, an {@code OPTIONAL} block, a list of {@code PREFIX}es — rather than a complete
   * query; such a text is {@linkplain TemplateExpansion#fragment() wrapped} as {@code SELECT *
   * WHERE { ... }} (after its prologue) so it parses. A complete query or update is expanded like
   * {@link #expand}.
   */
  public TemplateExpansion expandTemplateFile(String text) {
    TemplateExpansion expansion = expand(text);
    int body = fragmentBodyStart(expansion.text());
    return body < 0 ? expansion : expansion.asFragment(body);
  }

  /**
   * Where the body of a fragment starts — after leading comments and {@code PREFIX}/{@code BASE}
   * declarations — or {@code -1} when the text is a complete query or update.
   */
  static int fragmentBodyStart(String text) {
    int i = bodyStart(text);
    Matcher word = WORD.matcher(text).region(i, text.length());
    if (word.lookingAt() && QUERY_FORMS.contains(word.group().toUpperCase(Locale.ROOT))) {
      return -1;
    }
    return i;
  }

  /**
   * Where the body of a query starts — the offset of its first token after leading comments and
   * {@code PREFIX}/{@code BASE} declarations, usually the query form keyword.
   */
  public static int bodyStart(String text) {
    int i = skipTrivia(text, 0);
    Matcher prologue = PROLOGUE.matcher(text);
    while (i < text.length() && prologue.region(i, text.length()).lookingAt()) {
      i = skipTrivia(text, prologue.end());
    }
    return i;
  }

  /** Writes a configured graph as a SPARQL term. */
  static String graphTerm(String graph) {
    String g = graph.trim();
    if (g.startsWith("<") || g.startsWith("?") || g.startsWith("$")) {
      return g;
    }
    return "<" + g + ">";
  }

  // ---- Lexical helpers ------------------------------------------------------------------------

  /** Skips whitespace and comments from {@code i}. */
  private static int skipTrivia(String s, int i) {
    int j = i;
    while (j < s.length()) {
      char c = s.charAt(j);
      if (c == '#') {
        j = lineEnd(s, j);
      } else if (Character.isWhitespace(c)) {
        j++;
      } else {
        break;
      }
    }
    return j;
  }

  /**
   * The end of the comment, string literal, IRI or escaped character ({@code ex:\#_1}) starting at
   * {@code i}, or {@code i} when none starts there.
   */
  private static int skipLiteral(String s, int i) {
    char c = s.charAt(i);
    if (c == '#') {
      return lineEnd(s, i);
    }
    if (c == '"' || c == '\'') {
      return stringEnd(s, i);
    }
    if (c == '<') {
      int end = iriEnd(s, i);
      return end < 0 ? i : end;
    }
    if (c == '\\') {
      return Math.min(i + 2, s.length());
    }
    return i;
  }

  private static int lineEnd(String s, int i) {
    int nl = s.indexOf('\n', i);
    return nl < 0 ? s.length() : nl;
  }

  /** The end of the string literal starting at {@code i} (short or long, either quote). */
  private static int stringEnd(String s, int i) {
    char quote = s.charAt(i);
    String triple = String.valueOf(quote).repeat(3);
    boolean isLong = s.startsWith(triple, i);
    int j = i + (isLong ? 3 : 1);
    while (j < s.length()) {
      char c = s.charAt(j);
      if (c == '\\') {
        j += 2;
      } else if (isLong && s.startsWith(triple, j)) {
        return j + 3;
      } else if (!isLong && c == quote) {
        return j + 1;
      } else if (!isLong && c == '\n') {
        return j;
      } else {
        j++;
      }
    }
    return s.length();
  }

  /** The end of the IRI reference starting at {@code i}, or {@code -1} if none starts there. */
  private static int iriEnd(String s, int i) {
    for (int j = i + 1; j < s.length(); j++) {
      char c = s.charAt(j);
      if (c == '>') {
        return j + 1;
      }
      if (c == '\\' && (s.startsWith("u", j + 1) || s.startsWith("U", j + 1))) {
        continue;
      }
      if (c <= ' ' || c == '<' || c == '"' || c == '{' || c == '}' || c == '|' || c == '^'
          || c == '`' || c == '\\') {
        return -1;
      }
    }
    return -1;
  }

  /** The end of the variable name starting after the {@code ?}/{@code $} at {@code i}. */
  private static int variableEnd(String s, int i) {
    int j = i + 1;
    while (j < s.length() && isVariableChar(s.charAt(j))) {
      j++;
    }
    return j;
  }

  private static boolean isVariableChar(char c) {
    return Character.isLetterOrDigit(c)
        || c == '_'
        || c == 0xB7
        || (c >= 0x300 && c <= 0x36F)
        || c == 0x203F
        || c == 0x2040;
  }

  /** The indentation before {@code at} when only blanks precede it on its line, else "". */
  private static String leadingIndent(String s, int at) {
    int lineStart = s.lastIndexOf('\n', at - 1) + 1;
    for (int k = lineStart; k < at; k++) {
      char c = s.charAt(k);
      if (c != ' ' && c != '\t') {
        return "";
      }
    }
    return s.substring(lineStart, at);
  }

  /** Drops a byte-order mark and one trailing line break, so an include adds no blank line. */
  private static String normalizeTemplate(String content) {
    String c = !content.isEmpty() && content.charAt(0) == 0xFEFF ? content.substring(1) : content;
    if (c.endsWith("\r\n")) {
      return c.substring(0, c.length() - 2);
    }
    return c.endsWith("\n") ? c.substring(0, c.length() - 1) : c;
  }

  // ---- Expansion ------------------------------------------------------------------------------

  /** One expansion run: the output being built and the problems found. */
  private final class Expander {

    private final ExpansionBuilder out = new ExpansionBuilder();
    private final List<TemplateProblem> problems = new ArrayList<>();
    private int includes;

    /**
     * Expands {@code src} into the output.
     *
     * @param env the variable renaming in effect: variable name → replacement text.
     * @param chain the templates being expanded, outermost first, to detect include cycles.
     * @return whether {@code src} ends inside a comment, which would swallow whatever follows the
     *     directive that included it on the same line.
     */
    boolean expandInto(String src, Frame frame, Map<String, String> env, List<TemplateFile> chain) {
      Matcher directive = DIRECTIVE.matcher(src);
      int plain = 0;
      int i = 0;
      boolean endsInComment = false;
      while (i < src.length()) {
        char c = src.charAt(i);
        int end = skipLiteral(src, i);
        if (end > i) {
          out.copy(src, plain, i, frame, true);
          out.copy(src, i, end, frame, c != '"' && c != '\'');
          endsInComment = c == '#' && end == src.length();
          plain = end;
          i = end;
        } else if (c == '{'
            && src.startsWith("{{", i)
            && directive.region(i, src.length()).lookingAt()) {
          out.copy(src, plain, i, frame, true);
          String kind = directive.group(1);
          String body = directive.group(2).trim();
          int start = directive.start();
          end = directive.end();
          if ("graph".equals(kind)) {
            graph(body, start, end, frame);
          } else {
            include(body, src, start, end, frame, env, chain);
          }
          plain = end;
          i = end;
        } else if ((c == '?' || c == '$') && !env.isEmpty()) {
          end = variableEnd(src, i);
          String replacement = end > i + 1 ? env.get(src.substring(i + 1, end)) : null;
          if (replacement != null) {
            out.copy(src, plain, i, frame, true);
            out.insert(replacement, frame, i, end);
            plain = end;
          }
          i = Math.max(end, i + 1);
        } else {
          i++;
        }
      }
      out.copy(src, plain, src.length(), frame, true);
      return endsInComment;
    }

    private void graph(String name, int start, int end, Frame frame) {
      String graph = graphs.get(name);
      if (graph == null || graph.isBlank()) {
        problem(
            frame,
            start,
            end,
            name.isEmpty()
                ? "Graph placeholder without a name"
                : "Unknown graph placeholder '"
                    + name
                    + "' — add it to the \"graphs\" of the \"templates\" block in"
                    + " opencgmes.jsonc");
        String placeholder = UNMAPPED_GRAPH + name.replaceAll("[^A-Za-z0-9._-]", "_");
        out.insert("<" + placeholder + ">", frame, start, end);
        return;
      }
      out.insert(graphTerm(graph), frame, start, end);
    }

    private void include(
        String body,
        String src,
        int start,
        int end,
        Frame frame,
        Map<String, String> env,
        List<TemplateFile> chain) {
      includes++;
      if (includes == MAX_INCLUDES + 1) {
        problem(frame, start, end, TOO_MUCH_TEXT);
      }
      if (includes > MAX_INCLUDES || out.overflow() != null) {
        return;
      }
      int pathEnd = body.indexOf('|');
      String path = pathEnd < 0 ? body : body.substring(0, pathEnd).trim();
      Map<String, String> params = new LinkedHashMap<>();
      Matcher parts = PARAMETERS.matcher(body).region(path.length(), body.length());
      while (parts.find()) {
        String param = parts.group(1).trim();
        if (param.isEmpty()) {
          continue;
        }
        Matcher m = PARAMETER.matcher(param);
        if (!m.matches()) {
          problem(
              frame,
              start,
              end,
              "Malformed template parameter '" + param + "' — expected ?name=value");
          return;
        }
        params.put(m.group(1), resolveValue(m.group(2).trim(), env));
      }
      TemplateFile template = load(path, start, end, frame, chain);
      if (template == null) {
        return;
      }
      Map<String, String> nestedEnv = new HashMap<>(env);
      nestedEnv.putAll(params);
      String indent = frame.indent() + leadingIndent(src, start);
      Frame nested =
          frame.template() == null
              ? new Frame(template, start, end, indent)
              : new Frame(template, frame.topStart(), frame.topEnd(), indent);
      List<TemplateFile> nestedChain = new ArrayList<>(chain);
      nestedChain.add(template);
      String content = template.content();
      if (expandInto(content, nested, nestedEnv, nestedChain)) {
        out.insert("\n" + indent, nested, content.length(), content.length());
      }
    }

    /** Reads an included template, or reports why it cannot be and returns {@code null}. */
    private TemplateFile load(
        String path, int start, int end, Frame frame, List<TemplateFile> chain) {
      if (path.isEmpty()) {
        problem(frame, start, end, "Template include without a path");
        return null;
      }
      if (root == null) {
        problem(
            frame,
            start,
            end,
            "Cannot resolve template '" + path + "' — save the document so it has a folder");
        return null;
      }
      Path file;
      try {
        file = root.resolve(path).toAbsolutePath().normalize();
      } catch (InvalidPathException e) {
        problem(frame, start, end, "Not a valid template path: '" + path + "'");
        return null;
      }
      if (chain.stream().anyMatch(t -> t.file().equals(file))) {
        String cycle =
            chain.stream().map(TemplateFile::path).collect(Collectors.joining(" → "))
                + " → "
                + path;
        problem(frame, start, end, "Template include cycle: " + cycle);
        return null;
      }
      if (chain.size() >= MAX_DEPTH) {
        problem(
            frame,
            start,
            end,
            "Templates nested more than " + MAX_DEPTH + " levels deep at '" + path + "'");
        return null;
      }
      try {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
        if (!attributes.isRegularFile() || attributes.size() > MAX_LENGTH) {
          String reason = attributes.isRegularFile() ? "the file is too large" : "not a file";
          problem(frame, start, end, "Cannot read template '" + path + "': " + reason);
          return null;
        }
        String content = normalizeTemplate(Files.readString(file, StandardCharsets.UTF_8));
        return new TemplateFile(path, file, content, new LineIndex(content));
      } catch (NoSuchFileException e) {
        problem(frame, start, end, "Template not found: '" + path + "' (looked for " + file + ")");
      } catch (IOException e) {
        problem(frame, start, end, "Cannot read template '" + path + "': " + e.getMessage());
      }
      return null;
    }

    /** A parameter value that names a renamed variable takes that variable's replacement. */
    private String resolveValue(String value, Map<String, String> env) {
      Matcher m = VARIABLE.matcher(value);
      if (m.matches() && env.containsKey(m.group(1))) {
        return env.get(m.group(1));
      }
      return value;
    }

    /**
     * Records a problem at {@code src[start, end)}; inside a template, at the document's top-level
     * directive, naming the template and line.
     */
    private void problem(Frame frame, int start, int end, String message) {
      if (frame.template() == null) {
        problems.add(new TemplateProblem(start, end, message));
        return;
      }
      int line = frame.template().lines().line(start) + 1;
      problems.add(
          new TemplateProblem(
              frame.topStart(),
              frame.topEnd(),
              message + " (in " + frame.template().path() + ", line " + line + ")"));
    }
  }
}
