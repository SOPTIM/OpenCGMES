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

package de.soptim.opencgmes.cimvocabcheck.core.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.StringReader;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds a validation schema from the profiles held in an <a
 * href="https://github.com/SOPTIM/RDFArchitect">RDFArchitect</a> instance, so a workspace can
 * validate against the model as it is curated there instead of against files on disk.
 *
 * <p>The instance is read over the public REST API of RDFArchitect 2.0 — no SPARQL endpoint and no
 * direct access to its store are needed. Each schema of the workspace is exported as Turtle into a
 * named graph of an in-memory dataset, named after the schema, which is then handed to {@link
 * EndpointSchemaLoader}; profile detection, named-graph mapping and the schema index are therefore
 * exactly the same as for a SPARQL endpoint.
 *
 * <p>Workspaces in RDFArchitect belong to a browser session. This loader gets its own session, so a
 * {@link RdfArchitectSource#snapshot() snapshot} — which any session can load — always works, while
 * a plain {@link RdfArchitectSource#workspace() workspace} is only visible through the session of
 * the window holding it.
 */
public final class RdfArchitectSchemaLoader {

  private static final Logger LOG = LoggerFactory.getLogger(RdfArchitectSchemaLoader.class);
  private static final ObjectMapper JSON = new ObjectMapper();

  /** RDFArchitect's session cookie; its value is the session id an editor hands over. */
  public static final String SESSION_COOKIE = "RDFA_SESSION_ID";

  private RdfArchitectSchemaLoader() {}

  /**
   * Loads the schema addressed by {@code source} in a session of this loader's own.
   *
   * @param timeout per-request timeout
   * @throws RdfArchitectException when the instance cannot be reached or does not hold the
   *     requested workspace
   */
  public static EndpointSchema load(RdfArchitectSource source, Duration timeout) {
    return load(source, timeout, null);
  }

  /**
   * Loads the schema addressed by {@code source}, optionally borrowing a browser's session.
   *
   * <p>With a {@code sessionId}, the workspaces read are the ones that session is editing — the
   * working copy behind an open RDFArchitect window, unsaved changes included. That is the only way
   * to see a workspace live: RDFArchitect keeps one working copy per session and never publishes
   * it. A snapshot needs no session and is deliberately never loaded into a borrowed one, because
   * doing so would add a workspace to somebody's open editor.
   *
   * @param sessionId the value of that session's {@code RDFA_SESSION_ID} cookie, or {@code null}
   * @param timeout per-request timeout
   * @throws RdfArchitectException when the instance cannot be reached or does not hold the
   *     requested workspace
   */
  public static EndpointSchema load(RdfArchitectSource source, Duration timeout, String sessionId) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(timeout, "timeout");
    Dataset local = DatasetFactory.createTxnMem();
    String workspace;
    try (Client client = clientFor(source, timeout, sessionId)) {
      workspace = resolveWorkspace(client, source);
      List<String> schemas = client.listSchemas(workspace);
      LOG.info("RDFArchitect workspace {} holds {} schema(s)", workspace, schemas.size());

      for (String schema : schemas) {
        String turtle = client.fetchSchema(workspace, schema);
        Model model = ModelFactory.createDefaultModel();
        RDFParser.create().source(new StringReader(turtle)).lang(Lang.TURTLE).parse(model);
        local.addNamedModel(schema, model);
      }
    }
    try (SparqlGraphSource graphSource = new DatasetSparqlGraphSource(local)) {
      return EndpointSchemaLoader.load(graphSource).readFrom(workspace);
    } catch (Exception e) {
      if (e instanceof RuntimeException re) {
        throw re;
      }
      throw new RdfArchitectException("Error closing RDFArchitect source: " + e.getMessage(), e);
    }
  }

  /**
   * A change stamp for the workspace behind {@code source}: it differs whenever a schema of that
   * workspace has been edited, added or removed. Reading the change log is far cheaper than
   * exporting every schema, so a live schema can be checked often and refetched only when it
   * actually moved.
   *
   * <p>The stamp covers every entry's {@code changeId} and {@code undone}, as RDFArchitect's public
   * API asks of a tool watching for changes: an undo or redo flips {@code undone} and leaves the
   * newest {@code changeId} as it was.
   *
   * <p>A snapshot has none: it is immutable, so there is nothing to re-check — and asking would
   * mean loading it into a session again on every poll.
   *
   * @return an opaque stamp, or {@code null} for a snapshot
   * @throws RdfArchitectException when the change log cannot be read — kept apart from the snapshot
   *     case, because a caller that took a failed read for "nothing to watch" would stop watching
   */
  public static String changeStamp(RdfArchitectSource source, Duration timeout, String sessionId) {
    Objects.requireNonNull(source, "source");
    if (source.snapshot() != null) {
      return null;
    }
    try (Client client = clientFor(source, timeout, sessionId)) {
      String workspace = source.workspace();
      var stamp = new StringBuilder();
      client.listSchemas(workspace).forEach(schema -> stamp.append(schema).append(';'));
      stamp.append('|');
      for (JsonNode entry : client.changeLog(workspace)) {
        stamp
            .append(entry.path("changeId").asText(""))
            .append(entry.path("undone").asBoolean(false) ? "~" : "")
            .append(';');
      }
      return sha256(stamp.toString());
    }
  }

  /** The stamp kept in memory per watched workspace, which a long change log must not inflate. */
  private static String sha256(String value) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  /**
   * A client for {@code source}: one that borrows {@code sessionId} when given, except for a
   * snapshot, which is loadable from any session and must not be dropped into a borrowed one.
   */
  private static Client clientFor(RdfArchitectSource source, Duration timeout, String sessionId) {
    boolean borrow = sessionId != null && !sessionId.isBlank() && source.snapshot() == null;
    return new Client(source.baseUrl(), timeout, borrow ? sessionId : null);
  }

  /**
   * The workspace to read: a snapshot is loaded into this loader's session first, which is what
   * makes it readable at all, and then names the workspace {@code SNAPSHOT_<name>_<token>}.
   */
  private static String resolveWorkspace(Client client, RdfArchitectSource source) {
    if (source.snapshot() == null) {
      List<String> workspaces = client.listWorkspaces();
      if (!workspaces.contains(source.workspace())) {
        throw new RdfArchitectException(
            "RDFArchitect has no workspace \""
                + source.workspace()
                + "\" in "
                + (client.borrowsSession() ? "the connected session" : "a fresh session")
                + (workspaces.isEmpty()
                    ? " (it exposes none — workspaces belong to a session, so import the schema in"
                        + " the connected window, or address a snapshot instead)"
                    : "; it exposes " + workspaces));
      }
      return source.workspace();
    }
    client.loadSnapshot(source.snapshot());
    if (source.workspace() != null) {
      return source.workspace();
    }
    String suffix = "_" + source.snapshot();
    return client.listWorkspaces().stream()
        .filter(name -> name.endsWith(suffix))
        .findFirst()
        .orElseThrow(
            () ->
                new RdfArchitectException(
                    "RDFArchitect loaded snapshot "
                        + source.snapshot()
                        + " but exposes no workspace for it"));
  }

  /** Signals that an RDFArchitect instance could not be read. */
  public static final class RdfArchitectException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates an exception describing why the instance could not be read.
     *
     * @param message what could not be read, and why
     */
    public RdfArchitectException(String message) {
      super(message);
    }

    /**
     * Creates an exception describing why the instance could not be read.
     *
     * @param message what could not be read, and why
     * @param cause the underlying transport or parse failure
     */
    public RdfArchitectException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * A {@link CookieManager} that keeps a {@code Secure} cookie an instance set over plain {@code
   * http}.
   *
   * <p>An RDFArchitect set up for embedding marks its session cookie {@code Secure}, also on {@code
   * http://localhost}, where browsers accept it. A cookie manager never sends a {@code Secure}
   * cookie back over {@code http}, so every request after the first would land in a new, empty
   * session, and a snapshot loaded by one would be gone by the next. The instance sent it over
   * {@code http} itself; it is kept for that same scheme, and still scoped by the manager to the
   * host that set it — also across redirects, which is why this stays a cookie handler. A cookie
   * set over {@code https} keeps its {@code Secure} attribute.
   */
  static final class SessionCookies extends CookieHandler {
    private static final Pattern SECURE = Pattern.compile("(?i);\\s*secure\\s*(?=;|$)");
    private final CookieManager cookies = new CookieManager();

    @Override
    public Map<String, List<String>> get(URI uri, Map<String, List<String>> requestHeaders)
        throws IOException {
      return cookies.get(uri, requestHeaders);
    }

    @Override
    public void put(URI uri, Map<String, List<String>> responseHeaders) throws IOException {
      if (!"http".equalsIgnoreCase(uri.getScheme())) {
        cookies.put(uri, responseHeaders);
        return;
      }
      var kept = new HashMap<String, List<String>>();
      responseHeaders.forEach(
          (name, values) ->
              kept.put(
                  name,
                  name != null && name.toLowerCase(Locale.ROOT).startsWith("set-cookie")
                      ? values.stream().map(v -> SECURE.matcher(v).replaceAll("")).toList()
                      : values));
      cookies.put(uri, kept);
    }
  }

  /**
   * The slice of RDFArchitect's REST API this needs. All calls share one session (the {@code
   * RDFA_SESSION_ID} cookie), which is what a loaded snapshot is attached to.
   */
  private static final class Client implements AutoCloseable {
    private final String api;
    private final Duration timeout;
    private final HttpClient http;
    private final String sessionId;

    Client(String baseUrl, Duration timeout, String sessionId) {
      this.api = baseUrl + "/api";
      this.timeout = timeout;
      this.sessionId = sessionId;
      this.http =
          HttpClient.newBuilder()
              .connectTimeout(timeout)
              // An instance behind a reverse proxy routinely redirects (http to https, a trailing
              // slash); unfollowed, the redirect body would be parsed as the response.
              .followRedirects(HttpClient.Redirect.NORMAL)
              .cookieHandler(new SessionCookies())
              .build();
    }

    /**
     * Releases the client's selector thread and executor. A live workspace is polled for changes
     * every few seconds, so leaving them to the garbage collector would pile up threads for as long
     * as the workspace is open.
     */
    @Override
    public void close() {
      http.close();
    }

    boolean borrowsSession() {
      return sessionId != null;
    }

    /** The change log of a workspace, newest entry first. */
    JsonNode changeLog(String workspace) {
      JsonNode changes =
          readJson(get("/workspaces/" + encode(workspace) + "/changes", "application/json"));
      if (!changes.isArray()) {
        throw new RdfArchitectException(
            "RDFArchitect answered the change log of \"" + workspace + "\" with no list");
      }
      return changes;
    }

    void loadSnapshot(String token) {
      get("/snapshots/" + encode(token), "text/plain");
    }

    /** Workspace names of the session, each listed as a {@code {name, readOnly, prefixes}}. */
    List<String> listWorkspaces() {
      return names(readJson(get("/workspaces", "application/json")));
    }

    /** Schema names of a workspace, each listed as a {@code {name, keyword, versionIris, ...}}. */
    List<String> listSchemas(String workspace) {
      return names(
          readJson(get("/workspaces/" + encode(workspace) + "/schemas", "application/json")));
    }

    private static List<String> names(JsonNode listing) {
      var names = new ArrayList<String>();
      listing.forEach(node -> names.add(node.path("name").asText("")));
      return names;
    }

    String fetchSchema(String workspace, String schema) {
      return get(
          "/workspaces/" + encode(workspace) + "/schemas/" + encode(schema) + "/content",
          "text/turtle");
    }

    private JsonNode readJson(String body) {
      try {
        return JSON.readTree(body);
      } catch (IOException e) {
        throw new RdfArchitectException(
            "RDFArchitect returned malformed JSON: " + e.getMessage(), e);
      }
    }

    private String get(String path, String accept) {
      HttpRequest.Builder builder =
          HttpRequest.newBuilder()
              .uri(URI.create(api + path))
              .timeout(timeout)
              .header("Accept", accept)
              .GET();
      if (sessionId != null) {
        // Borrowing the browser's session is what makes its live workspaces readable.
        builder.header("Cookie", SESSION_COOKIE + "=" + sessionId);
      }
      HttpRequest request = builder.build();
      HttpResponse<String> response;
      try {
        response = http.send(request, HttpResponse.BodyHandlers.ofString());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new RdfArchitectException("Interrupted while reading " + api + path, e);
      } catch (SSLException e) {
        throw new RdfArchitectException(untrustedCertificate(api, e), e);
      } catch (IOException e) {
        throw new RdfArchitectException(
            "Could not reach RDFArchitect at " + api + path + ": " + e.getMessage(), e);
      }
      // 3xx too: what is left after NORMAL followed what it could is a redirect nothing can
      // follow (an https instance sending us to http, say), and its body is not the payload.
      if (response.statusCode() >= 300) {
        throw new RdfArchitectException(
            "GET " + path + " → HTTP " + response.statusCode() + describe(response.body()));
      }
      return response.body();
    }

    /**
     * A TLS failure deserves better than a PKIX stack trace: this JVM is not the editor's, so a
     * certificate the machine (or the IDE) already trusts still has to be trusted <em>here</em>.
     */
    private static String untrustedCertificate(String api, SSLException e) {
      return "Could not establish a trusted connection to RDFArchitect at "
          + api
          + " ("
          + e.getMessage()
          + "). If it uses a certificate from a private CA, that CA has to be trusted by the"
          + " language server's own JVM — add it to a truststore and pass"
          + " -Djavax.net.ssl.trustStore=<file> -Djavax.net.ssl.trustStorePassword=<password> in"
          + " the editor's Java arguments setting, or import it into the JDK's cacerts.";
    }

    private static String describe(String body) {
      String trimmed = body == null ? "" : body.strip();
      return trimmed.isEmpty() ? "" : " — " + trimmed.substring(0, Math.min(200, trimmed.length()));
    }

    /**
     * Percent-encoding for a <em>path</em> segment. {@link URLEncoder} writes form encoding, where
     * a space is {@code +} — but a server percent-decodes a path segment, so {@code +} would stay a
     * literal plus. Schemas are named after the files they were imported from, and those have
     * spaces in them.
     */
    private static String encode(String segment) {
      return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }
  }
}
