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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import de.soptim.opencgmes.cimvocabcheck.core.schema.RdfArchitectSchemaLoader.RdfArchitectException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests the RDFArchitect schema source against a stub of the public REST API of RDFArchitect 2.0,
 * wired to the shapes it serves: workspaces as {@code {name, readOnly, prefixes}} objects, schemas
 * as {@code {name, keyword, versionIris}} objects, a workspace change log as a list of {@code
 * {changeId, undone}} entries newest first, schema content as Turtle, and workspaces that only
 * appear once their snapshot has been loaded into the session.
 *
 * <p>Sessions are modelled as the real backend keeps them: a request without a session cookie gets
 * a new session, announced in a {@code Secure; SameSite=None} cookie — how an instance set up for
 * embedding sends it, also over plain {@code http} — and a loaded snapshot exists only in the
 * session that loaded it.
 */
public class RdfArchitectSchemaLoaderTest {

  private static final String TOKEN = "ffPKWuq2hw8WKBRn5VwEOA";
  private static final String SESSION = "4CD09ADDD8817D3369A57E60A9FDC506";
  private static final String SCHEMA = "Equipment";
  private static final String SNAPSHOT_WORKSPACE = "SNAPSHOT_profiles_" + TOKEN;

  /** A minimal CGMES-3.0-shaped profile: one ontology, one class, one attribute. */
  private static final String TURTLE =
      """
      @prefix cim:  <http://iec.ch/TC57/CIM100#> .
      @prefix cims: <http://iec.ch/TC57/1999/rdf-schema-extensions-19990926#> .
      @prefix owl:  <http://www.w3.org/2002/07/owl#> .
      @prefix rdf:  <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix dcat: <http://www.w3.org/ns/dcat#> .

      <http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0> a owl:Ontology ;
          owl:versionIRI <http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0> ;
          dcat:keyword "EQ" .

      cim:ACLineSegment a rdfs:Class ;
          rdfs:label "ACLineSegment" .

      cim:ACLineSegment.r a rdf:Property ;
          rdfs:label "r" ;
          rdfs:domain cim:ACLineSegment ;
          cims:dataType cim:Resistance .
      """;

  private HttpServer server;
  private final List<String> requested = new ArrayList<>();
  private final List<String> cookies = new ArrayList<>();

  /** The session the snapshot was loaded into, or {@code null} while it was not. */
  private String snapshotSession;

  private int sessionsHandedOut;
  private String changeId = "";
  private boolean undone;

  /** The name of the one schema the stub serves; a test gives it a space. */
  private String schemaName = SCHEMA;

  /** The workspace a borrowed session can see, as opposed to the snapshot one. */
  private static final String LIVE_WORKSPACE = "live";

  @Before
  public void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/", this::dispatch);
    server.start();
  }

  @After
  public void tearDown() {
    server.stop(0);
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private void dispatch(HttpExchange exchange) throws IOException {
    // getPath() is already percent-decoded, and that is all a server does to a path: a '+' in one
    // stays a plus. Decoding again (URLDecoder) would turn it into a space and hide a form-encoded
    // segment, which is exactly the bug schemasWithSpacesAreFetchedByName guards.
    String path = exchange.getRequestURI().getPath();
    requested.add(path);
    String cookie = exchange.getRequestHeaders().getFirst("Cookie");
    if (cookie != null) {
      cookies.add(cookie);
    }
    // A borrowed session sees the live workspace; a session of the loader's own sees only what it
    // loaded itself — which is how the real backend behaves.
    String session = sessionOf(cookie);
    if (session == null) {
      session = "own-" + ++sessionsHandedOut;
      exchange
          .getResponseHeaders()
          .add("Set-Cookie", "RDFA_SESSION_ID=" + session + "; Path=/; Secure; SameSite=None");
    }
    boolean borrowed = SESSION.equals(session);
    if (path.equals("/api/snapshots/" + TOKEN)) {
      snapshotSession = session;
      respond(exchange, 200, "loaded");
    } else if (path.equals("/api/workspaces")) {
      String name =
          borrowed ? LIVE_WORKSPACE : session.equals(snapshotSession) ? SNAPSHOT_WORKSPACE : null;
      respond(
          exchange,
          200,
          name == null ? "[]" : "[{\"name\":\"" + name + "\",\"readOnly\":false,\"prefixes\":[]}]");
    } else if (path.endsWith("/schemas")) {
      respond(
          exchange,
          200,
          "[{\"name\":\""
              + schemaName
              + "\",\"keyword\":\"EQ\",\"versionIris\":"
              + "[\"http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0\"]}]");
    } else if (path.endsWith("/schemas/" + schemaName + "/content")) {
      // The schema name has to arrive exactly as it was served above: a form-encoded space would
      // reach a server as a literal '+', and no schema is named that.
      respond(exchange, 200, TURTLE);
    } else if (path.endsWith("/changes")) {
      String entry =
          "{\"changeId\":\"" + changeId + "\",\"timestamp\":\"t\",\"undone\":" + undone + "}";
      respond(exchange, 200, changeId.isEmpty() ? "[]" : "[" + entry + "]");
    } else {
      respond(exchange, 404, "");
    }
  }

  private static String sessionOf(String cookie) {
    if (cookie == null) {
      return null;
    }
    for (String pair : cookie.split(";")) {
      String[] kv = pair.trim().split("=", 2);
      if (kv.length == 2 && kv[0].equals("RDFA_SESSION_ID")) {
        return kv[1];
      }
    }
    return null;
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private EndpointSchema load(String url) {
    return RdfArchitectSchemaLoader.load(RdfArchitectSource.parse(url), Duration.ofSeconds(10));
  }

  @Test
  public void buildsASchemaFromASnapshotLink() {
    EndpointSchema schema = load(baseUrl() + "/?snapshot=" + TOKEN);

    assertTrue(schema.hasSchema());
    assertEquals(
        "the link names no workspace, so the schema says which one it was read from",
        SNAPSHOT_WORKSPACE,
        schema.workspace());
    assertNotNull(schema.index());
    assertEquals(List.of(SCHEMA), schema.schemaGraphNames());
  }

  @Test
  public void loadsTheSnapshotBeforeReadingTheDataset() {
    load(baseUrl() + "/?snapshot=" + TOKEN);

    assertEquals("/api/snapshots/" + TOKEN, requested.get(0));
    assertTrue(requested.contains("/api/workspaces/" + SNAPSHOT_WORKSPACE + "/schemas"));
  }

  @Test
  public void acceptsAMainpageDeepLink() {
    EndpointSchema schema = load(baseUrl() + "/mainpage?snapshot=" + TOKEN + "&class=cim:Foo");

    assertTrue(schema.hasSchema());
  }

  @Test
  public void reportsAWorkspaceTheSessionCannotSee() {
    RdfArchitectException e =
        assertThrows(
            RdfArchitectException.class, () -> load(baseUrl() + "/?workspace=not-in-this-session"));

    assertTrue(e.getMessage(), e.getMessage().contains("workspaces belong to a session"));
  }

  /**
   * A workspace the instance does list is named in the error, which only works if the listing was
   * understood: read as bare strings, a list of objects collapses to empty names and the message
   * reports the instance as exposing nothing.
   */
  @Test
  public void namesTheWorkspacesTheSessionCanSee() {
    RdfArchitectException e =
        assertThrows(
            RdfArchitectException.class,
            () ->
                RdfArchitectSchemaLoader.load(
                    RdfArchitectSource.parse(baseUrl() + "/?workspace=not-the-live-one"),
                    Duration.ofSeconds(10),
                    SESSION));

    assertTrue(e.getMessage(), e.getMessage().contains("[" + LIVE_WORKSPACE + "]"));
  }

  /**
   * An undo or redo flips {@code undone} and leaves the newest {@code changeId} as it was, so a
   * stamp taken from the {@code changeId} alone would miss it; RDFArchitect's public API says to
   * compare both.
   */
  @Test
  public void anUndoMovesTheChangeStamp() {
    var source = RdfArchitectSource.parse(baseUrl() + "/?workspace=" + LIVE_WORKSPACE);
    changeId = "9f1c1c1e-0000-4000-8000-000000000002";
    String edited = RdfArchitectSchemaLoader.changeStamp(source, Duration.ofSeconds(10), SESSION);

    undone = true;
    String undoneStamp =
        RdfArchitectSchemaLoader.changeStamp(source, Duration.ofSeconds(10), SESSION);
    undone = false;

    assertNotEquals("an undo must move the stamp", edited, undoneStamp);
    assertEquals(
        "a redo restores the stamp it undid",
        edited,
        RdfArchitectSchemaLoader.changeStamp(source, Duration.ofSeconds(10), SESSION));
  }

  /**
   * A {@code Secure} session cookie an instance sets over plain {@code http} — how one set up for
   * embedding answers on {@code http://localhost} — comes back on the next request; one set over
   * {@code https} still never travels over {@code http}.
   */
  @Test
  public void keepsASecureCookieOnlyForTheSchemeThatSetIt() throws IOException {
    var cookies = new RdfArchitectSchemaLoader.SessionCookies();
    Map<String, List<String>> secure =
        Map.of("Set-Cookie", List.of("RDFA_SESSION_ID=abc; Path=/; Secure; SameSite=None"));

    cookies.put(URI.create("http://localhost:3000/api/session"), secure);
    assertEquals(
        List.of("RDFA_SESSION_ID=abc"),
        cookies.get(URI.create("http://localhost:3000/api/workspaces"), Map.of()).get("Cookie"));

    var overHttps = new RdfArchitectSchemaLoader.SessionCookies();
    overHttps.put(URI.create("https://host/api/session"), secure);
    assertTrue(
        overHttps
            .get(URI.create("http://host/api/workspaces"), Map.of())
            .getOrDefault("Cookie", List.of())
            .isEmpty());
    assertEquals(
        List.of("RDFA_SESSION_ID=abc"),
        overHttps.get(URI.create("https://host/api/workspaces"), Map.of()).get("Cookie"));
  }

  @Test
  public void reportsAnUnreachableInstance() {
    RdfArchitectException e =
        assertThrows(
            RdfArchitectException.class,
            () ->
                RdfArchitectSchemaLoader.load(
                    RdfArchitectSource.parse("http://127.0.0.1:1/?snapshot=" + TOKEN),
                    Duration.ofSeconds(2)));

    assertTrue(e.getMessage(), e.getMessage().contains("Could not reach RDFArchitect"));
  }

  @Test
  public void readsALiveDatasetThroughABorrowedSession() {
    EndpointSchema schema =
        RdfArchitectSchemaLoader.load(
            RdfArchitectSource.parse(baseUrl() + "/?workspace=" + LIVE_WORKSPACE),
            Duration.ofSeconds(10),
            SESSION);

    assertTrue(schema.hasSchema());
    assertTrue(
        "every request must carry the borrowed session",
        cookies.stream().allMatch(c -> c.contains(SESSION)));
    assertFalse("a live dataset needs no snapshot", requested.contains("/api/snapshots/" + TOKEN));
  }

  @Test
  public void neverLoadsASnapshotIntoABorrowedSession() {
    // Loading one would add a dataset to somebody's open editor, so the snapshot gets its own
    // session even when a session was offered.
    RdfArchitectSchemaLoader.load(
        RdfArchitectSource.parse(baseUrl() + "/?snapshot=" + TOKEN),
        Duration.ofSeconds(10),
        SESSION);

    assertTrue(requested.contains("/api/snapshots/" + TOKEN));
    assertTrue(
        "the snapshot must not be loaded into the borrowed session",
        cookies.stream().noneMatch(c -> c.contains(SESSION)));
  }

  @Test
  public void changeStampFollowsTheChangeLog() {
    var source = RdfArchitectSource.parse(baseUrl() + "/?workspace=" + LIVE_WORKSPACE);

    String before = RdfArchitectSchemaLoader.changeStamp(source, Duration.ofSeconds(10), SESSION);
    changeId = "9f1c1c1e-0000-4000-8000-000000000001";
    String after = RdfArchitectSchemaLoader.changeStamp(source, Duration.ofSeconds(10), SESSION);

    assertNotNull(before);
    assertNotEquals("an edit in RDFArchitect must move the stamp", before, after);
  }

  @Test
  public void changeStampFailsWhenTheInstanceCannotBeRead() {
    // Not null: that is a snapshot's answer, and a caller would read it as "nothing to watch".
    assertThrows(
        RdfArchitectException.class,
        () ->
            RdfArchitectSchemaLoader.changeStamp(
                RdfArchitectSource.parse("http://127.0.0.1:1/?workspace=nope"),
                Duration.ofSeconds(2),
                null));
  }

  /**
   * Schemas are named after the files they were imported from, so a space in one is ordinary. Form
   * encoding would write it as {@code +}, which a server reads as a literal plus and cannot
   * resolve.
   */
  @Test
  public void schemasWithSpacesAreFetchedByName() {
    schemaName = "EQ Profile";

    EndpointSchema schema =
        RdfArchitectSchemaLoader.load(
            RdfArchitectSource.parse(baseUrl() + "/?workspace=" + LIVE_WORKSPACE),
            Duration.ofSeconds(10),
            SESSION);

    assertTrue(schema.hasSchema());
    assertEquals(List.of("EQ Profile"), schema.schemaGraphNames());
  }

  @Test
  public void aSnapshotIsNotPolledForChanges() {
    // It is immutable, and asking would mean loading it into a session again on every poll.
    assertNull(
        RdfArchitectSchemaLoader.changeStamp(
            RdfArchitectSource.parse(baseUrl() + "/?snapshot=" + TOKEN),
            Duration.ofSeconds(10),
            null));
    assertTrue("nothing may be requested for a snapshot's stamp", requested.isEmpty());
  }

  /**
   * An instance behind a reverse proxy: the API answers where the proxy points, not where asked.
   */
  @Test
  public void followsARedirectToTheInstance() throws IOException {
    HttpServer proxy = redirectingProxy(307);
    try {
      assertTrue(load(proxyUrl(proxy) + "/?snapshot=" + TOKEN).hasSchema());
    } finally {
      proxy.stop(0);
    }
  }

  /**
   * A borrowed session is a credential for the instance it was borrowed from. A redirect to another
   * origin — a single sign-on page in front of the instance, say — must not carry it there: the
   * HTTP client drops a {@code Cookie} header set on the request when a redirect leaves its origin.
   */
  @Test
  public void neverForwardsABorrowedSessionToAnotherOrigin() throws IOException {
    HttpServer proxy = redirectingProxy(302);
    try {
      // The stub behind the redirect is another origin (another port), as far as cookies go.
      assertThrows(
          RdfArchitectException.class,
          () ->
              RdfArchitectSchemaLoader.load(
                  RdfArchitectSource.parse(proxyUrl(proxy) + "/?workspace=" + LIVE_WORKSPACE),
                  Duration.ofSeconds(10),
                  SESSION));

      assertFalse("the redirect target was reached", requested.isEmpty());
      assertTrue(
          "the borrowed session must not reach another origin: " + cookies,
          cookies.stream().noneMatch(c -> c.contains(SESSION)));
    } finally {
      proxy.stop(0);
    }
  }

  /** A 3xx nobody followed is still a redirect: reported as one, not parsed as the payload. */
  @Test
  public void reportsARedirectItCannotFollow() throws IOException {
    HttpServer proxy = redirectingProxy(300);
    try {
      RdfArchitectException e =
          assertThrows(
              RdfArchitectException.class, () -> load(proxyUrl(proxy) + "/?snapshot=" + TOKEN));

      assertTrue(e.getMessage(), e.getMessage().contains("HTTP 300"));
    } finally {
      proxy.stop(0);
    }
  }

  private HttpServer redirectingProxy(int status) throws IOException {
    HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    proxy.createContext(
        "/api/",
        exchange -> {
          exchange
              .getResponseHeaders()
              .add("Location", baseUrl() + exchange.getRequestURI().toString());
          exchange.sendResponseHeaders(status, -1);
          exchange.close();
        });
    proxy.start();
    return proxy;
  }

  private static String proxyUrl(HttpServer proxy) {
    return "http://127.0.0.1:" + proxy.getAddress().getPort();
  }

  @Test
  public void resolvesABareDatasetNameAgainstTheConnectedInstance() {
    RdfArchitectSource source = RdfArchitectSource.parse("cgmes-3.0", "http://host:3000/");

    assertEquals("http://host:3000", source.baseUrl());
    assertEquals("cgmes-3.0", source.workspace());
    assertNull(source.snapshot());
  }

  @Test
  public void rejectsABareDatasetNameWithoutAConnectedInstance() {
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> RdfArchitectSource.parse("cgmes-3.0"));

    assertTrue(e.getMessage(), e.getMessage().contains("no RDFArchitect session is connected"));
  }

  @Test
  public void loadsTheSnapshotBehindASnapshotDatasetName() {
    // The name a loaded snapshot has in the address bar — what a user copies into a config. It
    // exists only in sessions that loaded that snapshot, so the token has to be recovered from it.
    EndpointSchema schema = load(baseUrl() + "/?workspace=" + SNAPSHOT_WORKSPACE);

    assertTrue(schema.hasSchema());
    assertTrue(requested.contains("/api/snapshots/" + TOKEN));
  }

  @Test
  public void aBareSnapshotDatasetNameAlsoLoadsIt() {
    RdfArchitectSource source = RdfArchitectSource.parse(SNAPSHOT_WORKSPACE, baseUrl());

    assertEquals(TOKEN, source.snapshot());
    assertEquals(SNAPSHOT_WORKSPACE, source.workspace());
    assertTrue(RdfArchitectSchemaLoader.load(source, Duration.ofSeconds(10), SESSION).hasSchema());
    assertTrue(
        "a snapshot must not be loaded into the borrowed session",
        cookies.stream().noneMatch(c -> c.contains(SESSION)));
  }

  @Test
  public void takesTheWholeTokenWhenItContainsAnUnderscore() {
    // Real tokens are base64url, so "_" occurs inside them — splitting on the last one truncates.
    RdfArchitectSource source =
        RdfArchitectSource.parse("SNAPSHOT_cimnotebook-test_iLdGrIScuO2wWUtWv_NDvw", "http://host");

    assertEquals("iLdGrIScuO2wWUtWv_NDvw", source.snapshot());
  }

  @Test
  public void takesTheTokenWhenTheDatasetNameContainsUnderscores() {
    RdfArchitectSource source =
        RdfArchitectSource.parse("SNAPSHOT_my_profile_set_ffPKWuq2hw8WKBRn5VwEOA", "http://host");

    assertEquals("ffPKWuq2hw8WKBRn5VwEOA", source.snapshot());
  }

  @Test
  public void acceptsASnapshotGivenAsItsDatasetName() {
    // ?snapshot= with the name from the address bar rather than the token behind it.
    RdfArchitectSource source =
        RdfArchitectSource.parse("http://host/?snapshot=SNAPSHOT_profiles_" + TOKEN);

    assertEquals(TOKEN, source.snapshot());
  }

  @Test
  public void treatsAnOrdinaryNameStartingWithSnapshotAsADataset() {
    RdfArchitectSource source = RdfArchitectSource.parse("SNAPSHOT_", "http://host:3000");

    assertNull(source.snapshot());
  }

  @Test
  public void parsesSnapshotAndDatasetLinks() {
    RdfArchitectSource snapshot = RdfArchitectSource.parse("http://host:3000/?snapshot=abc");
    assertEquals("http://host:3000", snapshot.baseUrl());
    assertEquals("abc", snapshot.snapshot());

    RdfArchitectSource dataset =
        RdfArchitectSource.parse("https://host/rdfa/mainpage?workspace=eq");
    assertEquals("https://host/rdfa", dataset.baseUrl());
    assertEquals("eq", dataset.workspace());
  }

  @Test
  public void rejectsALinkWithoutADatasetOrSnapshot() {
    assertThrows(
        IllegalArgumentException.class, () -> RdfArchitectSource.parse("http://localhost:3000/"));
  }
}
