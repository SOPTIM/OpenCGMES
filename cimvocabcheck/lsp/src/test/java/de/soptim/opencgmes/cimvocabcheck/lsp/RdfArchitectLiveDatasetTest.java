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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import de.soptim.opencgmes.cimvocabcheck.lsp.notebook.NotebookCommandHandler;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import org.apache.jena.graph.NodeFactory;
import org.eclipse.lsp4j.ExecuteCommandParams;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests reading a <em>live</em> RDFArchitect dataset: the editor connects the window it embeds, the
 * language server borrows that session, and an edit made over there is picked up.
 *
 * <p>The stub serves a dataset only to a request carrying the connected session, mirroring how the
 * real backend keeps one working copy per session.
 */
public class RdfArchitectLiveDatasetTest {

  private static final String SESSION = "4CD09ADDD8817D3369A57E60A9FDC506";
  private static final String WORKSPACE = "cgmes-3.0";
  private static final String CIM = "http://iec.ch/TC57/CIM100#";

  /** The workspace's only schema, with one class that the edit below adds a sibling to. */
  private String turtle = profile("Breaker");

  private static String profile(String... classes) {
    StringBuilder ttl =
        new StringBuilder(
            """
            @prefix cim:  <http://iec.ch/TC57/CIM100#> .
            @prefix owl:  <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix dcat: <http://www.w3.org/ns/dcat#> .

            <http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0> a owl:Ontology ;
                owl:versionIRI <http://iec.ch/TC57/ns/CIM/CoreEquipment-EU/3.0> ;
                dcat:keyword "EQ" .
            """);
    for (String name : classes) {
      ttl.append("cim:")
          .append(name)
          .append(" a rdfs:Class ; rdfs:label \"")
          .append(name)
          .append("\" .\n");
    }
    return ttl.toString();
  }

  /** A minimal ENTSO-E RDFS profile — the schema the config switches over to below. */
  private static final String SCHEMA_RDF =
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
               xmlns:cims="http://iec.ch/TC57/1999/rdf-schema-extensions-19990926#"
               xmlns:rdfs="http://www.w3.org/2000/01/rdf-schema#"
               xmlns:cim="http://iec.ch/TC57/2013/CIM-schema-cim16#">
        <rdf:Description rdf:about="http://entsoe.eu/TestExt#TestVersion.shortName">
          <rdfs:domain rdf:resource="http://entsoe.eu/TestExt#TestVersion"/>
          <cims:isFixed rdf:datatype="http://www.w3.org/2001/XMLSchema#string">EQ</cims:isFixed>
        </rdf:Description>
        <rdf:Description rdf:about="http://entsoe.eu/TestExt#TestVersion.entsoeURI">
          <rdfs:domain rdf:resource="http://entsoe.eu/TestExt#TestVersion"/>
          <cims:isFixed rdf:datatype="http://www.w3.org/2001/XMLSchema#string">http://example.org/TestProfile/1</cims:isFixed>
        </rdf:Description>
        <rdfs:Class rdf:about="http://iec.ch/TC57/2013/CIM-schema-cim16#Breaker">
          <rdfs:label>Breaker</rdfs:label>
        </rdfs:Class>
      </rdf:RDF>
      """;

  private HttpServer server;
  private String changeId = "";

  /** Held requests: a test opens this to prove a caller was not waiting behind the instance. */
  private volatile java.util.concurrent.CountDownLatch gate;

  /** Whether the instance answers at all — an outage, as far as a caller can tell. */
  private volatile boolean down;

  /**
   * Whether the change log answers — an instance without one, or one briefly failing to serve it.
   */
  private volatile boolean changeLogDown;

  /** Whether graph content can be exported — a refetch that fails half-way. */
  private volatile boolean contentDown;

  /** Whether the workspace holds no schema yet, as one created but not yet filled. */
  private volatile boolean empty;

  /** Whether the connected session has no workspace at all yet, as before a first import. */
  private volatile boolean absent;

  private final java.util.concurrent.atomic.AtomicInteger contentRequests =
      new java.util.concurrent.atomic.AtomicInteger();

  private final java.util.concurrent.atomic.AtomicInteger requests =
      new java.util.concurrent.atomic.AtomicInteger();
  private final java.util.List<String> cookiesSeen = new java.util.ArrayList<>();
  private final java.util.concurrent.atomic.AtomicInteger changeLogPolls =
      new java.util.concurrent.atomic.AtomicInteger();

  @Before
  public void setUp() throws IOException {
    SchemaManager.liveCheckInterval = Duration.ofMillis(50);
    SchemaManager.failureTtl = Duration.ofMillis(100);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/", this::dispatch);
    server.start();
  }

  @After
  public void tearDown() {
    if (gate != null) {
      gate.countDown();
    }
    server.stop(0);
    SchemaManager.liveCheckInterval = Duration.ofSeconds(3);
    SchemaManager.failureTtl = Duration.ofSeconds(30);
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private void dispatch(HttpExchange exchange) throws IOException {
    requests.incrementAndGet();
    java.util.concurrent.CountDownLatch held = gate;
    if (held != null) {
      try {
        held.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    String requested = exchange.getRequestURI().getPath();
    if (requested.endsWith("/content")) {
      contentRequests.incrementAndGet();
    }
    if (down
        || (changeLogDown && requested.endsWith("/changes"))
        || (contentDown && requested.endsWith("/content"))) {
      exchange.sendResponseHeaders(503, -1);
      exchange.close();
      return;
    }
    // getPath() is percent-decoded, which is all a server does to a path — decoding again would
    // turn a form-encoded '+' back into a space and hide the difference between the two.
    String path = exchange.getRequestURI().getPath();
    String cookie = exchange.getRequestHeaders().getFirst("Cookie");
    if (cookie != null) {
      cookiesSeen.add(cookie);
    }
    boolean connected = SESSION.equals(cookieValue(cookie));
    String body;
    if (path.equals("/api/workspaces")) {
      // Without the connected session there is nothing to see — workspaces live in a session.
      body =
          connected && !absent
              ? "[{\"name\":\"" + WORKSPACE + "\",\"readOnly\":false,\"prefixes\":[]}]"
              : "[]";
    } else if (path.endsWith("/schemas")) {
      body = empty ? "[]" : "[{\"name\":\"EQ\",\"keyword\":\"EQ\"}]";
    } else if (path.endsWith("/content")) {
      body = turtle;
    } else if (path.endsWith("/changes")) {
      changeLogPolls.incrementAndGet();
      body =
          changeId.isEmpty()
              ? "[]"
              : "[{\"changeId\":\"" + changeId + "\",\"timestamp\":\"t\",\"undone\":false}]";
    } else {
      body = null;
    }
    byte[] bytes = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private static String cookieValue(String cookie) {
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

  /** Resolves the schema, waiting for the asynchronous load to land. */
  private Optional<ResolvedSchema> resolve(SchemaManager manager, String ref)
      throws InterruptedException {
    String source = RdfArchitectDirective.SCHEME + ref;
    for (int i = 0; i < 100; i++) {
      Optional<ResolvedSchema> resolved = manager.resolveSchema(source, null);
      if (resolved.isPresent()) {
        return resolved;
      }
      Thread.sleep(50);
    }
    return Optional.empty();
  }

  private static boolean knows(ResolvedSchema schema, String className) {
    return !schema.api().schemaIndex().findClass(NodeFactory.createURI(CIM + className)).isEmpty();
  }

  @Test
  public void readsADatasetOfTheConnectedWindow() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);

      // The document names the workspace only; the instance comes from the connection.
      Optional<ResolvedSchema> resolved = resolve(manager, WORKSPACE);

      assertTrue(
          "a bare workspace name must resolve once a window is connected", resolved.isPresent());
      assertTrue(knows(resolved.get(), "Breaker"));
    } finally {
      manager.shutdown();
    }
  }

  @Test
  public void picksUpAnEditMadeInRdfArchitect() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      ResolvedSchema before = resolve(manager, WORKSPACE).orElseThrow();
      assertFalse("the class is added below", knows(before, "Disconnector"));

      // Somebody adds a class in the RDFArchitect window: content and change log move together.
      turtle = profile("Breaker", "Disconnector");
      changeId = "9f1c1c1e-0000-4000-8000-000000000001";

      boolean seen = false;
      for (int i = 0; i < 100 && !seen; i++) {
        Thread.sleep(50);
        seen =
            manager
                .resolveSchema(RdfArchitectDirective.SCHEME + WORKSPACE, null)
                .map(rs -> knows(rs, "Disconnector"))
                .orElse(false);
      }

      assertTrue("the edit must reach validation without a reload by hand", seen);
    } finally {
      manager.shutdown();
    }
  }

  @Test
  public void withoutAConnectionABareDatasetNameIsReported() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      // Nothing connected: the name has no instance to be looked up in.
      assertTrue(manager.resolveSchema(RdfArchitectDirective.SCHEME + WORKSPACE, null).isEmpty());
    } finally {
      manager.shutdown();
    }
  }

  @Test
  public void connectingDropsWhatAnotherSessionHadServed() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      assertTrue(resolve(manager, WORKSPACE).isPresent());

      // A different window: its session cannot see this workspace, so the cached schema must go.
      manager.connectRdfArchitect(baseUrl(), "SOME-OTHER-SESSION");

      assertTrue(
          "a schema from the previous session must not survive",
          manager.resolveSchema(RdfArchitectDirective.SCHEME + WORKSPACE, null).isEmpty());
    } finally {
      manager.shutdown();
    }
  }

  @Test
  public void neverSendsTheSessionToAnotherInstance() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);

      // The config names an instance of its own — the same server here, but under a different
      // address, so it is a different instance as far as a credential is concerned.
      String elsewhere =
          "http://localhost:" + server.getAddress().getPort() + "/?workspace=" + WORKSPACE;
      resolve(manager, elsewhere);

      assertTrue(
          "the connected session must not be handed to an instance the config named itself",
          cookiesSeen.stream().noneMatch(c -> c.contains(SESSION)));
    } finally {
      manager.shutdown();
    }
  }

  @Test
  public void theCommandConnectsAndDisconnects() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      var workspace =
          new SparqlWorkspaceService(
              manager,
              new SparqlTextDocumentService(manager, new NotebookDefaults()),
              new NotebookCommandHandler(),
              new NotebookDefaults());

      Object connected = run(workspace, baseUrl(), SESSION);
      assertEquals(Map.of("connected", true, "url", baseUrl()), connected);
      assertEquals(Optional.of(baseUrl()), manager.connectedRdfArchitect());

      Object disconnected = run(workspace, baseUrl(), null);
      assertEquals(Map.of("connected", false, "url", ""), disconnected);
      assertEquals(Optional.empty(), manager.connectedRdfArchitect());
    } finally {
      manager.shutdown();
    }
  }

  /**
   * A client that spells "no session" as an explicit JSON {@code null} disconnects, like one that
   * simply leaves the argument off.
   *
   * <p>The two forms travel differently: lsp4j hands a JSON {@code null} over as {@link JsonNull},
   * which is a {@code JsonElement} but not a primitive — read as a string it would become {@code
   * "null"} and connect a session by that name. The in-process form the test above uses carries a
   * Java {@code null} instead, so it cannot catch this.
   */
  @Test
  public void aJsonNullSessionDisconnectsLikeAMissingOne() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      var workspace =
          new SparqlWorkspaceService(
              manager,
              new SparqlTextDocumentService(manager, new NotebookDefaults()),
              new NotebookCommandHandler(),
              new NotebookDefaults());

      Object connected =
          runWire(workspace, new JsonPrimitive(baseUrl()), new JsonPrimitive(SESSION));
      assertEquals(Map.of("connected", true, "url", baseUrl()), connected);

      Object disconnected = runWire(workspace, new JsonPrimitive(baseUrl()), JsonNull.INSTANCE);
      assertEquals(Map.of("connected", false, "url", ""), disconnected);
      assertEquals(Optional.empty(), manager.connectedRdfArchitect());
    } finally {
      manager.shutdown();
    }
  }

  /**
   * A workspace that stops naming RDFArchitect must stop being polled for edits over there — the
   * poll is armed per config, and only a reload can disarm it.
   */
  @Test
  public void aConfigThatDropsRdfArchitectStopsBeingPolled() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-live");
    Path config = workspace.resolve("opencgmes.jsonc");
    Path schema = workspace.resolve("profile.rdf");
    java.nio.file.Files.writeString(schema, SCHEMA_RDF);
    java.nio.file.Files.writeString(
        config, "{ \"cimvocabcheck\": { \"rdfArchitect\": \"" + WORKSPACE + "\" } }");

    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace);
      for (int i = 0; i < 100 && manager.getApi().isEmpty(); i++) {
        Thread.sleep(50);
      }
      assertTrue(
          "the workspace schema must come from RDFArchitect first", manager.getApi().isPresent());

      // The user points the config at a schema file instead.
      java.nio.file.Files.writeString(
          config, "{ \"cimvocabcheck\": { \"schemas\": [\"profile.rdf\"] } }");
      manager.reloadAsync();
      for (int i = 0; i < 100; i++) {
        Thread.sleep(50);
        if (manager
            .workspaceSchemaFor(workspace)
            .map(ws -> ws.definitionIndex() != null)
            .orElse(false)) {
          break;
        }
      }

      int polls = changeLogPolls.get();
      for (int i = 0; i < 10; i++) {
        Thread.sleep(20);
        manager.workspaceSchemaFor(workspace);
      }
      assertEquals(
          "nothing in RDFArchitect backs this workspace any more", polls, changeLogPolls.get());
    } finally {
      manager.shutdown();
      java.nio.file.Files.deleteIfExists(schema);
      java.nio.file.Files.deleteIfExists(config);
      java.nio.file.Files.deleteIfExists(workspace);
    }
  }

  /**
   * A config below the workspace root is resolved on whichever thread asked for the schema — a
   * validate, hover, completion or definition request. Reading RDFArchitect there would hold that
   * thread for as long as the instance takes to answer, so the load has to happen elsewhere.
   */
  @Test(timeout = 60_000)
  public void aNestedConfigReadsRdfArchitectOffTheRequestThread() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-nested");
    Path nested = java.nio.file.Files.createDirectories(workspace.resolve("queries"));
    java.nio.file.Files.writeString(
        nested.resolve("opencgmes.jsonc"),
        "{ \"cimvocabcheck\": { \"rdfArchitect\": \"" + WORKSPACE + "\" } }");

    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace); // the root itself has no config

      gate = new java.util.concurrent.CountDownLatch(1);
      // Would block until the gate opens if the instance were read here.
      assertTrue(
          "a document must not wait for RDFArchitect to answer",
          manager.workspaceSchemaFor(nested).isEmpty());
      gate.countDown();
      gate = null;

      assertTrue("and the schema must still arrive", await(manager, nested));
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * A file that fails to load fails the same way every time; an instance that cannot be reached
   * does not. The workspace must come back on its own once it can be.
   */
  @Test(timeout = 60_000)
  public void anInstanceThatComesBackIsPickedUpAgain() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-retry");
    java.nio.file.Files.writeString(
        workspace.resolve("opencgmes.jsonc"),
        "{ \"cimvocabcheck\": { \"rdfArchitect\": \"" + WORKSPACE + "\" } }");

    SchemaManager manager = new SchemaManager();
    try {
      down = true;
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace);
      for (int i = 0; i < 200 && requests.get() == 0; i++) {
        Thread.sleep(20);
      }
      assertTrue("the failing load must have been attempted", requests.get() > 0);
      assertTrue("and must have left no schema", manager.workspaceSchemaFor(workspace).isEmpty());

      down = false;

      assertTrue("the workspace must recover without being reloaded", await(manager, workspace));
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * A change log that could not be read when the schema was loaded is read again later; giving up
   * on it would leave the schema stale for the rest of the session without a word.
   */
  @Test(timeout = 60_000)
  public void editsAreNoticedAfterTheChangeLogFailedToAnswerOnce() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      changeLogDown = true;
      manager.connectRdfArchitect(baseUrl(), SESSION);
      ResolvedSchema before = resolve(manager, WORKSPACE).orElseThrow();
      assertFalse(knows(before, "Disconnector"));

      changeLogDown = false;
      turtle = profile("Breaker", "Disconnector");
      changeId = "9f1c1c1e-0000-4000-8000-000000000001";

      assertTrue("the edit must still be picked up", awaitClass(manager, "Disconnector"));
    } finally {
      manager.shutdown();
    }
  }

  /**
   * An edit over there refetches the schema, and that refetch takes a while or may fail. Documents
   * keep validating against the schema they had in the meantime, instead of dropping to a syntax
   * check — and the edit is still picked up once the instance can serve it.
   */
  @Test(timeout = 60_000)
  public void aRefetchKeepsServingTheSchemaItReplaces() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      resolve(manager, WORKSPACE).orElseThrow();

      contentDown = true;
      turtle = profile("Breaker", "Disconnector");
      changeId = "9f1c1c1e-0000-4000-8000-000000000001";

      int contentBefore = contentRequests.get();
      for (int i = 0; i < 200 && contentRequests.get() == contentBefore; i++) {
        manager.resolveSchema(RdfArchitectDirective.SCHEME + WORKSPACE, null);
        Thread.sleep(20);
      }
      assertTrue("the edit must have triggered a refetch", contentRequests.get() > contentBefore);
      for (int i = 0; i < 20; i++) {
        assertTrue(
            "the schema must be served while its refetch fails",
            manager.resolveSchema(RdfArchitectDirective.SCHEME + WORKSPACE, null).isPresent());
        Thread.sleep(20);
      }

      contentDown = false;
      assertTrue("the edit must arrive once it can be read", awaitClass(manager, "Disconnector"));
    } finally {
      manager.shutdown();
    }
  }

  /**
   * Switching windows while a load of the previous one is still running: that load read another
   * session's datasets, so what it brings back must not be cached for this one.
   */
  @Test(timeout = 60_000)
  public void aLoadStartedBeforeASwitchIsNotCachedForTheNewSession() throws Exception {
    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      gate = new java.util.concurrent.CountDownLatch(1);
      assertTrue(manager.resolveSchema(RdfArchitectDirective.SCHEME + WORKSPACE, null).isEmpty());
      awaitRequest();

      // The new window's session cannot see the workspace.
      manager.connectRdfArchitect(baseUrl(), "SOME-OTHER-SESSION");
      gate.countDown();
      gate = null;

      for (int i = 0; i < 40; i++) {
        assertTrue(
            "the previous session's schema must not be served",
            manager.resolveSchema(RdfArchitectDirective.SCHEME + WORKSPACE, null).isEmpty());
        Thread.sleep(50);
      }
    } finally {
      manager.shutdown();
    }
  }

  /** {@link #aLoadStartedBeforeASwitchIsNotCachedForTheNewSession} for a config's schema. */
  @Test(timeout = 60_000)
  public void aConfigLoadStartedBeforeASwitchIsNotCachedForTheNewSession() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-switch");
    Path nested = java.nio.file.Files.createDirectories(workspace.resolve("queries"));
    java.nio.file.Files.writeString(
        nested.resolve("opencgmes.jsonc"),
        "{ \"cimvocabcheck\": { \"rdfArchitect\": \"" + WORKSPACE + "\" } }");

    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace); // the root itself has no config
      gate = new java.util.concurrent.CountDownLatch(1);
      assertTrue(manager.workspaceSchemaFor(nested).isEmpty());
      awaitRequest();

      manager.connectRdfArchitect(baseUrl(), "SOME-OTHER-SESSION");
      gate.countDown();
      gate = null;

      for (int i = 0; i < 40; i++) {
        assertTrue(
            "the previous session's schema must not be served",
            manager.workspaceSchemaFor(nested).isEmpty());
        Thread.sleep(50);
      }
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * An edit in RDFArchitect re-reads the schema of the config naming it, and nothing else: a
   * document under that config keeps its schema until the new one lands, instead of dropping to a
   * syntax check while the whole workspace reloads, and the refreshed load is not announced again.
   */
  @Test(timeout = 60_000)
  public void anEditBehindANestedConfigRefreshesThatSchemaQuietly() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-refresh");
    Path nested = java.nio.file.Files.createDirectories(workspace.resolve("queries"));
    java.nio.file.Files.writeString(nested.resolve("opencgmes.jsonc"), rdfArchitectConfig());

    SchemaManager manager = new SchemaManager();
    List<String> messages = new CopyOnWriteArrayList<>();
    manager.setClient(recordingClient(messages));
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace); // the root itself has no config
      assertTrue(await(manager, nested));
      long announced = loadAnnouncements(messages);

      turtle = profile("Breaker", "Disconnector");
      changeId = "9f1c1c1e-0000-4000-8000-000000000001";

      boolean seen = false;
      for (int i = 0; i < 200 && !seen; i++) {
        Optional<WorkspaceSchema> schema = manager.workspaceSchemaFor(nested);
        assertTrue("the schema must be served while it is refreshed", schema.isPresent());
        seen = knowsClass(schema.get(), "Disconnector");
        Thread.sleep(20);
      }

      assertTrue("the edit must arrive", seen);
      assertEquals("a refresh must not be announced", announced, loadAnnouncements(messages));
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * A refresh after an edit that the instance fails to serve keeps the workspace schema loaded
   * before, as a directive's refresh does, and the edit still arrives once it can be read.
   */
  @Test(timeout = 60_000)
  public void aRefreshThatFailsKeepsTheWorkspaceSchema() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-keep");
    java.nio.file.Files.writeString(workspace.resolve("opencgmes.jsonc"), rdfArchitectConfig());

    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace);
      for (int i = 0; i < 200 && manager.getApi().isEmpty(); i++) {
        Thread.sleep(20);
      }
      assertTrue("the workspace schema must load first", manager.getApi().isPresent());

      contentDown = true;
      turtle = profile("Breaker", "Disconnector");
      changeId = "9f1c1c1e-0000-4000-8000-000000000001";

      int contentBefore = contentRequests.get();
      for (int i = 0; i < 200 && contentRequests.get() == contentBefore; i++) {
        manager.workspaceSchemaFor(workspace);
        Thread.sleep(20);
      }
      assertTrue("the edit must have triggered a refetch", contentRequests.get() > contentBefore);
      for (int i = 0; i < 20; i++) {
        assertTrue(
            "the schema must be served while its refetch fails",
            manager.workspaceSchemaFor(workspace).isPresent());
        Thread.sleep(20);
      }

      contentDown = false;
      boolean seen = false;
      for (int i = 0; i < 200 && !seen; i++) {
        seen =
            manager
                .workspaceSchemaFor(workspace)
                .map(ws -> knowsClass(ws, "Disconnector"))
                .orElse(false);
        Thread.sleep(50);
      }
      assertTrue("the edit must arrive once it can be read", seen);
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * A config edited while its RDFArchitect load is still running: what that load brings back was
   * read for the config as it was, and must not replace the schema the reload built for it now.
   */
  @Test(timeout = 60_000)
  public void aLoadStartedBeforeAReloadDoesNotReplaceTheReloadedSchema() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-reload");
    Path nested = java.nio.file.Files.createDirectories(workspace.resolve("queries"));
    Path config = nested.resolve("opencgmes.jsonc");
    java.nio.file.Files.writeString(nested.resolve("profile.rdf"), SCHEMA_RDF);
    java.nio.file.Files.writeString(config, rdfArchitectConfig());

    SchemaManager manager = new SchemaManager();
    try {
      var loaded = new java.util.concurrent.CountDownLatch(1);
      manager.addOnLoadedCallback(loaded::countDown);
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace); // the root itself has no config
      assertTrue(loaded.await(10, java.util.concurrent.TimeUnit.SECONDS));

      gate = new java.util.concurrent.CountDownLatch(1);
      assertTrue(manager.workspaceSchemaFor(nested).isEmpty());
      awaitRequest();

      java.nio.file.Files.writeString(
          config, "{ \"cimvocabcheck\": { \"schemas\": [\"profile.rdf\"] } }");
      manager.reloadAsync();
      boolean reloaded = false;
      for (int i = 0; i < 200 && !reloaded; i++) {
        reloaded = fromFiles(manager, nested);
        Thread.sleep(20);
      }
      assertTrue("the reload must build the schema from the file", reloaded);

      gate.countDown();
      gate = null;
      for (int i = 0; i < 40; i++) {
        assertTrue(
            "the load started for the previous config must not replace it",
            fromFiles(manager, nested));
        Thread.sleep(50);
      }
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * A workspace that holds no schema yet is watched like any other: a profile imported into it
   * later is an edit, and is picked up without a reload or a reconnect.
   */
  @Test(timeout = 60_000)
  public void aWorkspaceFilledAfterItWasReadIsPickedUp() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-empty");
    java.nio.file.Files.writeString(workspace.resolve("opencgmes.jsonc"), rdfArchitectConfig());

    SchemaManager manager = new SchemaManager();
    try {
      empty = true;
      var loaded = new java.util.concurrent.CountDownLatch(1);
      manager.addOnLoadedCallback(loaded::countDown);
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace);
      assertTrue(loaded.await(10, java.util.concurrent.TimeUnit.SECONDS));
      assertTrue("an empty workspace has no schema", manager.getApi().isEmpty());

      // A profile is imported into it over there.
      empty = false;
      changeId = "9f1c1c1e-0000-4000-8000-000000000001";

      boolean seen = false;
      for (int i = 0; i < 200 && !seen; i++) {
        manager.workspaceSchemaFor(workspace);
        seen = manager.getApi().isPresent();
        Thread.sleep(20);
      }
      assertTrue("the imported profile must be picked up", seen);
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * Switching to another window drops the workspace schema read through the previous one at once,
   * rather than serving it until the reload for the new window has read it again.
   */
  @Test(timeout = 60_000)
  public void aConnectionChangeDropsThePrimarySchemaReadThroughThePreviousOne() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-switch-primary");
    java.nio.file.Files.writeString(workspace.resolve("opencgmes.jsonc"), rdfArchitectConfig());

    SchemaManager manager = new SchemaManager();
    try {
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace);
      for (int i = 0; i < 200 && manager.getApi().isEmpty(); i++) {
        Thread.sleep(20);
      }
      assertTrue("the workspace schema must load first", manager.getApi().isPresent());

      // The reload for the new window is held at the instance, so whatever is served meanwhile is
      // what the switch itself left behind.
      gate = new java.util.concurrent.CountDownLatch(1);
      manager.connectRdfArchitect(baseUrl(), "SOME-OTHER-SESSION");

      assertTrue("the previous session's schema must be dropped", manager.getApi().isEmpty());
      gate.countDown();
      gate = null;
      for (int i = 0; i < 20; i++) {
        Thread.sleep(50);
        assertTrue(
            "and not come back: the new session cannot see the workspace",
            manager.getApi().isEmpty());
      }
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * An editor that imported the schema into the connected session asks for it to be read again: a
   * workspace that did not exist when it was last looked for is picked up at once, rather than
   * after the failure window and only once some document asks for its schema.
   */
  @Test(timeout = 60_000)
  public void aRefreshPicksUpAWorkspaceImportedAfterTheConnection() throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-refresh-cmd");
    java.nio.file.Files.writeString(workspace.resolve("opencgmes.jsonc"), rdfArchitectConfig());
    SchemaManager.failureTtl = Duration.ofSeconds(30);

    SchemaManager manager = new SchemaManager();
    try {
      absent = true;
      // Once for connecting, once when the load that finds no workspace has finished.
      var loaded = new java.util.concurrent.CountDownLatch(2);
      manager.addOnLoadedCallback(loaded::countDown);
      manager.connectRdfArchitect(baseUrl(), SESSION);
      manager.loadAsync(workspace);
      assertTrue(loaded.await(10, java.util.concurrent.TimeUnit.SECONDS));
      assertTrue("no workspace yet, so no schema", manager.getApi().isEmpty());

      // The editor imports the schema, creating the workspace, and says so.
      absent = false;
      var service =
          new SparqlWorkspaceService(
              manager,
              new SparqlTextDocumentService(manager, new NotebookDefaults()),
              new NotebookCommandHandler(),
              new NotebookDefaults());
      service
          .executeCommand(
              new ExecuteCommandParams(SparqlWorkspaceService.CMD_REFRESH_RDFARCHITECT, List.of()))
          .get();

      boolean seen = false;
      for (int i = 0; i < 200 && !seen; i++) {
        seen = manager.getApi().isPresent();
        Thread.sleep(20);
      }
      assertTrue("the imported workspace must be read without waiting out the failure", seen);
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
  }

  /**
   * A config that names RDFArchitect is configured, so when it yields no schema the user is told
   * why, and not to add {@code "schemas"}: with no window connected, before the first import
   * created the workspace, with an empty workspace, and with an instance that does not answer.
   */
  @Test(timeout = 60_000)
  public void aConfigNamingRdfArchitectIsNotReportedAsUnconfigured() throws Exception {
    assertSaysWhy(
        "no RDFArchitect session is connected", messagesOfLoad(rdfArchitectConfig(), false));
    absent = true;
    assertSaysWhy("has no workspace", messagesOfLoad(rdfArchitectConfig(), true));
    absent = false;
    empty = true;
    assertSaysWhy("validating SPARQL syntax only", messagesOfLoad(rdfArchitectConfig(), true));
    down = true;
    assertSaysWhy(
        "could not load the schema from RDFArchitect", messagesOfLoad(rdfArchitectConfig(), true));

    List<String> unconfigured = messagesOfLoad("{ \"cimvocabcheck\": {} }", false);
    assertTrue(unconfigured.toString(), reportsUnconfigured(unconfigured));
  }

  private static void assertSaysWhy(String reason, List<String> messages) {
    assertTrue(messages.toString(), messages.stream().anyMatch(m -> m.contains(reason)));
    assertFalse(messages.toString(), reportsUnconfigured(messages));
  }

  private static boolean reportsUnconfigured(List<String> messages) {
    return messages.stream().anyMatch(m -> m.contains("no schema configured"));
  }

  /** What the user is told while a workspace with {@code config} at its root loads. */
  private List<String> messagesOfLoad(String config, boolean connect) throws Exception {
    Path workspace = java.nio.file.Files.createTempDirectory("rdfa-messages");
    java.nio.file.Files.writeString(workspace.resolve("opencgmes.jsonc"), config);
    SchemaManager manager = new SchemaManager();
    List<String> messages = new CopyOnWriteArrayList<>();
    try {
      // Once for connecting, once when the load has finished.
      var loaded = new java.util.concurrent.CountDownLatch(connect ? 2 : 1);
      manager.addOnLoadedCallback(loaded::countDown);
      if (connect) {
        manager.connectRdfArchitect(baseUrl(), SESSION);
      }
      manager.setClient(recordingClient(messages));
      manager.loadAsync(workspace);
      assertTrue(loaded.await(10, java.util.concurrent.TimeUnit.SECONDS));
    } finally {
      manager.shutdown();
      deleteTree(workspace);
    }
    return messages;
  }

  private static String rdfArchitectConfig() {
    return "{ \"cimvocabcheck\": { \"rdfArchitect\": \"" + WORKSPACE + "\" } }";
  }

  /** Whether the schema for {@code docDir} was built from schema files, which index definitions. */
  private static boolean fromFiles(SchemaManager manager, Path docDir) {
    return manager.workspaceSchemaFor(docDir).map(ws -> ws.definitionIndex() != null).orElse(false);
  }

  private static boolean knowsClass(WorkspaceSchema schema, String className) {
    return !schema.api().schemaIndex().findClass(NodeFactory.createURI(CIM + className)).isEmpty();
  }

  private static long loadAnnouncements(List<String> messages) {
    return messages.stream().filter(m -> m.contains("schema loaded from RDFArchitect")).count();
  }

  /** A language client that records the messages it is asked to show, and ignores the rest. */
  private static LanguageClient recordingClient(List<String> messages) {
    return (LanguageClient)
        Proxy.newProxyInstance(
            LanguageClient.class.getClassLoader(),
            new Class<?>[] {LanguageClient.class},
            (proxy, method, args) -> {
              if ("showMessage".equals(method.getName())) {
                messages.add(((MessageParams) args[0]).getMessage());
              }
              return null;
            });
  }

  /** Waits until a request has reached the stub. */
  private void awaitRequest() throws InterruptedException {
    for (int i = 0; i < 200 && requests.get() == 0; i++) {
      Thread.sleep(20);
    }
    assertTrue("a load must have reached the instance", requests.get() > 0);
  }

  /** Asks for the workspace's schema until it knows {@code className}. */
  private static boolean awaitClass(SchemaManager manager, String className)
      throws InterruptedException {
    for (int i = 0; i < 200; i++) {
      if (manager
          .resolveSchema(RdfArchitectDirective.SCHEME + WORKSPACE, null)
          .map(rs -> knows(rs, className))
          .orElse(false)) {
        return true;
      }
      Thread.sleep(50);
    }
    return false;
  }

  /** Asks for {@code docDir}'s schema until it is there, the way an editor keeps asking. */
  private static boolean await(SchemaManager manager, Path docDir) throws InterruptedException {
    for (int i = 0; i < 200; i++) {
      if (manager.workspaceSchemaFor(docDir).isPresent()) {
        return true;
      }
      Thread.sleep(50);
    }
    return false;
  }

  private static void deleteTree(Path root) throws IOException {
    try (var paths = java.nio.file.Files.walk(root)) {
      paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  private static Object run(SparqlWorkspaceService workspace, String... args)
      throws ExecutionException, InterruptedException {
    return workspace
        .executeCommand(
            new ExecuteCommandParams(
                SparqlWorkspaceService.CMD_CONNECT_RDFARCHITECT,
                java.util.Arrays.stream(args).map(a -> (Object) a).toList()))
        .get();
  }

  /** The same command as {@link #run}, with the Gson elements lsp4j delivers over the wire. */
  private static Object runWire(SparqlWorkspaceService workspace, JsonElement... args)
      throws ExecutionException, InterruptedException {
    return workspace
        .executeCommand(
            new ExecuteCommandParams(
                SparqlWorkspaceService.CMD_CONNECT_RDFARCHITECT,
                java.util.Arrays.stream(args).map(a -> (Object) a).toList()))
        .get();
  }
}
