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
package de.soptim.opencgmes.cimnotebook.intellij

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.net.ssl.CertificateManager
import com.redhat.devtools.lsp4ij.LanguageServerManager
import org.eclipse.lsp4j.ExecuteCommandParams
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.swing.Icon

/**
 * Hands the workspace's configured schema to RDFArchitect and keeps track of what was handed over.
 *
 * Where the import lands depends on whether the tool window's session is connected. With one, it
 * goes into that session and stays editable, so later edits are read live — and a workspace of
 * that name already there is left alone: RDFArchitect would add the files next to its schemas rather
 * than replace them, and what was edited there is what validation reads. Without a connected
 * session, the import runs in a fresh session of its own and reaches the browser through a
 * read-only snapshot — the only bridge between two sessions.
 *
 * What was sent is remembered per project ([Handoff]) so the tool window can offer an import when
 * nothing is over there yet, and an update once the schema files have changed.
 */
object RdfArchitectSchemaHandoff {
    private val LOG = Logger.getInstance(RdfArchitectSchemaHandoff::class.java)
    private const val SERVER_ID = "cimvocabcheck-lsp"
    private const val CMD_SCHEMA_INFO = "cimvocabcheck.schemaInfo"
    private const val CMD_REFRESH = "cimvocabcheck.refreshRdfArchitect"
    private const val HANDOFF_KEY = "cimnotebook.rdfArchitect.handoff"
    private const val OPT_OUT_KEY = "cimnotebook.rdfArchitect.handoff.optOut"
    private const val NOTIFICATION_GROUP = "CIMNotebook"
    private const val SHOW = "Show in RDFArchitect"

    /** An instance that is gone must not hold a background task for the OS's connect timeout. */
    private val PROBE_TIMEOUT: Duration = Duration.ofSeconds(10)

    /** How often, and how long at most, an RDFArchitect import job is polled for its outcome. */
    private val IMPORT_POLL_INTERVAL: Duration = Duration.ofMillis(300)
    private val IMPORT_TIMEOUT: Duration = Duration.ofMinutes(10)

    /**
     * How long one request may take. The upload carries every schema file, so it gets the time a
     * slow link needs for megabytes; everything else is a small answer.
     */
    private val UPLOAD_TIMEOUT: Duration = Duration.ofMinutes(5)
    private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(30)

    /** How often a request in flight looks whether the user cancelled it. */
    private const val CANCEL_CHECK_MS = 200L

    /** What was last sent, to which instance. */
    data class Handoff(
        val url: String,
        val workspace: String,
        /** The snapshot bridging into the view's session, or null when it went to that session. */
        val snapshot: String?,
        val fingerprint: String,
        val sentAt: String,
    )

    private data class SchemaInfo(
        val configFile: String,
        val schemaFiles: List<String>,
    )

    /**
     * Imports the workspace schema and opens the result in the tool window.
     *
     * @param docUri the focused document, so nearest-config resolution starts there
     * @param termIri a term to land on afterwards — used when the send was offered because that
     *     term could not be found
     */
    fun send(
        project: Project,
        base: String,
        docUri: String?,
        termIri: String? = null,
    ) {
        ProgressManager.getInstance().run(
            object : Task.Backgroundable(project, "Sending schema to RDFArchitect", true) {
                /** The workspace an import that failed or was cancelled left in the connected session. */
                private var leftBehind: String? = null

                override fun run(indicator: ProgressIndicator) {
                    indicator.text = "Resolving workspace schema…"
                    val info = requestSchemaInfo(project, docUri)
                    if (info == null) {
                        invokeLater {
                            Messages.showInfoMessage(
                                project,
                                "No schema configured — add schemas to opencgmes.jsonc first.",
                                "CIMNotebook",
                            )
                        }
                        return
                    }
                    // With a connected view the import goes into *its* session, so the workspace is
                    // the one on screen — editable, and read live by the language server. Without
                    // one, a snapshot is still the only bridge into whatever session the view gets.
                    val session =
                        RdfArchitectSessionBridge
                            .connection(project)
                            ?.takeIf { it.url == base.trimEnd('/') }
                    val workspace = workspaceNameFor(info.configFile)
                    var token: String? = null
                    val notes: List<String>
                    RdfArchitectClient(base, session?.id, indicator).use { client ->
                        if (session != null && workspace in client.listWorkspaces()) {
                            invokeLater {
                                offerToShow(
                                    project,
                                    "RDFArchitect already has workspace \"$workspace\" in this session, so it " +
                                        "is not overwritten: it is what validation reads, with any edits made " +
                                        "there. To start over from the schema files, delete the workspace in " +
                                        "RDFArchitect and send the schema again.",
                                    Messages.getInformationIcon(),
                                    workspaceLink(base, workspace, null, termIri),
                                )
                            }
                            return
                        }
                        indicator.text = "Uploading ${info.schemaFiles.size} schema file(s)…"
                        val import = {
                            client.importSchemas(workspace, info.schemaFiles.map(Path::of)) { status ->
                                val progress = RdfArchitectImport.progress(status)
                                indicator.text = "Importing schema into RDFArchitect"
                                indicator.text2 = progress.message
                                indicator.isIndeterminate = progress.fraction == null
                                progress.fraction?.let { indicator.fraction = it }
                            }
                        }
                        notes =
                            if (session == null) {
                                import()
                            } else {
                                RdfArchitectImport.intoSession(
                                    workspace,
                                    run = import,
                                    listWorkspaces = { client.listWorkspaces(cancellable = false) },
                                    refresh = { refreshLanguageServer(project) },
                                    onLeftBehind = { leftBehind = workspace },
                                )
                            }
                        notes.forEach { LOG.warn("RDFArchitect import into \"$workspace\": $it") }
                        indicator.text2 = ""
                        if (session == null) {
                            indicator.isIndeterminate = true
                            client.disableEditing(workspace)
                            indicator.text = "Creating snapshot…"
                            token = client.createSnapshot(workspace)
                        }
                    }
                    remember(
                        project,
                        Handoff(
                            url = base,
                            workspace = workspace,
                            snapshot = token,
                            fingerprint = fingerprint(info.schemaFiles),
                            sentAt =
                                java.time.Instant
                                    .now()
                                    .toString(),
                        ),
                    )
                    val url = workspaceLink(base, workspace, token, termIri)
                    invokeLater { RdfArchitectToolWindowFactory.openUrl(project, url) }
                    if (notes.isNotEmpty()) {
                        notify(
                            project,
                            "The schema was sent, with notes from RDFArchitect's import:<br>" +
                                notes.joinToString("<br>") { StringUtil.escapeXmlEntities(it) },
                            NotificationType.WARNING,
                        )
                    }
                }

                override fun onCancel() {
                    val workspace = leftBehind
                    val message = RdfArchitectImport.describeEnd("Sending the schema was cancelled.", workspace)
                    notify(
                        project,
                        StringUtil.escapeXmlEntities(message),
                        NotificationType.INFORMATION,
                        workspace?.let { workspaceLink(base, it, null, termIri) },
                    )
                }

                override fun onThrowable(error: Throwable) {
                    val workspace = leftBehind
                    val message =
                        RdfArchitectImport.describeEnd(
                            "Send Schema to RDFArchitect failed: ${error.message}",
                            workspace,
                        )
                    invokeLater {
                        if (workspace == null) {
                            Messages.showErrorDialog(project, message, "CIMNotebook")
                        } else {
                            offerToShow(
                                project,
                                message,
                                Messages.getErrorIcon(),
                                workspaceLink(base, workspace, null, termIri),
                            )
                        }
                    }
                }
            },
        )
    }

    /**
     * Explains what became of a send into the connected session, and offers to show the workspace
     * that is there instead ([url]). Must be called on the EDT.
     */
    private fun offerToShow(
        project: Project,
        message: String,
        icon: Icon,
        url: String,
    ) {
        val choice =
            Messages.showOkCancelDialog(
                project,
                message,
                "CIMNotebook",
                SHOW,
                "Close",
                icon,
            )
        if (choice == Messages.OK) {
            RdfArchitectToolWindowFactory.openUrl(project, url)
        }
    }

    /**
     * Offers to send the schema when the tool window opens, so the feature does not depend on the
     * user finding the action.
     *
     * With a connected session, the tool window's session is the one that matters: a workspace of
     * that name already there is the user's working copy — edited there, and read live by
     * validation — so nothing is offered at all. Otherwise what can be checked is what this project
     * sent: the snapshot bridging into the tool window still resolves as long as the backend has it
     * — an instance that restarted loses in-memory snapshots, which reads exactly like never having
     * imported. The schema files are fingerprinted as well, so a schema edited after the last send
     * offers an update instead of silently serving a stale model.
     */
    fun offerIfNeeded(
        project: Project,
        base: String,
        termIri: String?,
    ) {
        if (PropertiesComponent.getInstance(project).getBoolean(OPT_OUT_KEY)) {
            return
        }
        ProgressManager.getInstance().run(
            object : Task.Backgroundable(project, "Checking RDFArchitect schema", false) {
                override fun run(indicator: ProgressIndicator) {
                    val info = requestSchemaInfo(project, null) ?: return
                    val session =
                        RdfArchitectSessionBridge
                            .connection(project)
                            ?.takeIf { it.url == base.trimEnd('/') }
                    if (session != null) {
                        val held =
                            RdfArchitectClient(base, session.id, indicator).use { client ->
                                workspaceNameFor(info.configFile) in client.listWorkspaces()
                            }
                        if (held) {
                            return
                        }
                    }
                    val previous = remembered(project).takeIf { session == null }
                    val live = previous?.takeIf { it.url == base && snapshotLoads(base, it) }
                    if (live?.fingerprint == fingerprint(info.schemaFiles)) {
                        return
                    }
                    invokeLater { prompt(project, base, live != null, termIri) }
                }

                override fun onThrowable(error: Throwable) {
                    // Never let the offer get in the way of opening the tool window.
                    LOG.info("RDFArchitect schema check failed: ${error.message}")
                }
            },
        )
    }

    private fun prompt(
        project: Project,
        base: String,
        stale: Boolean,
        termIri: String?,
    ) {
        val message =
            if (stale) {
                "The workspace schema changed since it was sent to RDFArchitect. Update it?"
            } else {
                "This project's schema is not in RDFArchitect yet. Import it?"
            }
        val choice =
            Messages.showYesNoCancelDialog(
                project,
                message,
                "CIMNotebook",
                if (stale) "Update" else "Import",
                "Not Now",
                "Never for This Project",
                Messages.getQuestionIcon(),
            )
        when (choice) {
            Messages.YES -> send(project, base, null, termIri)
            Messages.CANCEL -> PropertiesComponent.getInstance(project).setValue(OPT_OUT_KEY, true)
            else -> Unit
        }
    }

    private fun invokeLater(action: () -> Unit) = ApplicationManager.getApplication().invokeLater(action)

    private fun remember(
        project: Project,
        handoff: Handoff,
    ) = PropertiesComponent.getInstance(project).setValue(HANDOFF_KEY, Gson().toJson(handoff))

    private fun remembered(project: Project): Handoff? =
        PropertiesComponent
            .getInstance(project)
            .getValue(HANDOFF_KEY)
            ?.let {
                runCatching { Gson().fromJson(it, Handoff::class.java) }.getOrNull()
            }

    /**
     * Whether the snapshot a send bridged through still loads — loading it into a throwaway session
     * is the probe. A send into the connected session made no snapshot; that is checked by name.
     */
    private fun snapshotLoads(
        base: String,
        handoff: Handoff,
    ): Boolean {
        val snapshot = handoff.snapshot ?: return false
        return runCatching {
            val request =
                HttpRequest
                    .newBuilder(
                        URI.create(
                            base.trimEnd('/') + "/api/snapshots/" +
                                URLEncoder.encode(snapshot, StandardCharsets.UTF_8),
                        ),
                    ).timeout(PROBE_TIMEOUT)
                    .GET()
                    .build()
            // The IDE's trust store, like every other call to the instance: with the plain client a
            // certificate from a private CA fails the handshake here, the probe answers "not
            // there", and the import is offered again on every single open.
            RdfArchitectSessionBridge.probe(request).statusCode() < 400
        }.getOrDefault(false)
    }

    /** Identifies a set of schema files by their paths and contents, to detect edits since a send. */
    private fun fingerprint(files: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (file in files.sorted()) {
            digest.update(file.toByteArray(StandardCharsets.UTF_8))
            digest.update(Files.readAllBytes(Path.of(file)))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Has the language server read RDFArchitect again now (`cimvocabcheck.refreshRdfArchitect`) rather
     * than after its retry delay: a moment ago it may have found the connected session without the
     * workspace just imported.
     */
    private fun refreshLanguageServer(project: Project) {
        LanguageServerManager
            .getInstance(project)
            .getLanguageServer(SERVER_ID)
            .thenCompose { item ->
                item?.workspaceService?.executeCommand(ExecuteCommandParams(CMD_REFRESH, emptyList()))
                    ?: java.util.concurrent.CompletableFuture
                        .completedFuture(null)
            }.exceptionally {
                LOG.info("Could not have the language server read RDFArchitect again: ${it.message}")
                null
            }
    }

    /** Blocks (on the background task thread) for the server's schemaInfo result. */
    private fun requestSchemaInfo(
        project: Project,
        docUri: String?,
    ): SchemaInfo? {
        val result =
            LanguageServerManager
                .getInstance(project)
                .getLanguageServer(SERVER_ID)
                .thenCompose { item ->
                    if (item == null) {
                        throw IllegalStateException(
                            "CIMLangServer is not running. Open a SPARQL or SHACL file first.",
                        )
                    }
                    item.workspaceService.executeCommand(
                        ExecuteCommandParams(CMD_SCHEMA_INFO, listOfNotNull<Any>(docUri)),
                    )
                }.get(30, TimeUnit.SECONDS)
        return extractSchemaInfo(result)
    }

    /** The schemaInfo result fields, tolerating Gson and in-process shapes. */
    private fun extractSchemaInfo(result: Any?): SchemaInfo? =
        when (result) {
            is JsonObject -> {
                val config = result.get("configFile")?.takeIf { it.isJsonPrimitive }?.asString
                val files =
                    result
                        .getAsJsonArray("schemaFiles")
                        ?.mapNotNull { el -> el.takeIf { it.isJsonPrimitive }?.asString }
                if (config != null && !files.isNullOrEmpty()) SchemaInfo(config, files) else null
            }

            is Map<*, *> -> {
                val config = result["configFile"] as? String
                val files = (result["schemaFiles"] as? List<*>)?.filterIsInstance<String>()
                if (config != null && !files.isNullOrEmpty()) SchemaInfo(config, files) else null
            }

            else -> {
                null
            }
        }

    /** Shows a notification, with an action opening [showUrl] in the tool window when given. */
    private fun notify(
        project: Project,
        content: String,
        type: NotificationType,
        showUrl: String? = null,
    ) {
        val notification =
            NotificationGroupManager
                .getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification("CIMNotebook", content, type)
        if (showUrl != null) {
            notification.addAction(
                NotificationAction.createSimpleExpiring(SHOW) {
                    RdfArchitectToolWindowFactory.openUrl(project, showUrl)
                },
            )
        }
        notification.notify(project)
    }

    /**
     * Workspace name for the imported schema: the config file's directory name, sanitised.
     *
     * A relative path has no directory to name it after — the parent of `./opencgmes.jsonc` is
     * `"."` — and a workspace called "." is not a name anybody asked for. The VS Code extension
     * resolves the same case to the same fallback; the two must not disagree about what a
     * workspace is called.
     */
    internal fun workspaceNameFor(configFile: String): String {
        val dir =
            Path
                .of(configFile)
                .parent
                ?.fileName
                ?.toString()
                ?.takeUnless { it == "." || it == ".." }
                ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return dir?.ifEmpty { null } ?: "cimnotebook"
    }

    /**
     * The link that opens what was just imported: the workspace itself when it went into the view's
     * own session, or the snapshot that bridges into it otherwise — RDFArchitect loads a snapshot as
     * `SNAPSHOT_<workspace>_<token>` and then opens the parameters the link carries. A [termIri] is
     * forwarded so the app lands on that term.
     */
    internal fun workspaceLink(
        base: String,
        workspace: String,
        token: String?,
        termIri: String?,
    ): String {
        val term = termIri?.let { "&class=" + URLEncoder.encode(it, StandardCharsets.UTF_8) } ?: ""
        if (token == null) {
            return base.trimEnd('/') + "/mainpage?workspace=" +
                URLEncoder.encode(workspace, StandardCharsets.UTF_8) + term
        }
        val encodedToken = URLEncoder.encode(token, StandardCharsets.UTF_8)
        val encodedWorkspace = URLEncoder.encode("SNAPSHOT_${workspace}_$token", StandardCharsets.UTF_8)
        return base.trimEnd('/') + "/?snapshot=$encodedToken&workspace=$encodedWorkspace$term"
    }

    /**
     * Minimal client for the public REST API of RDFArchitect 2.0. RDFArchitect scopes workspaces to
     * the backend session (`RDFA_SESSION_ID` cookie), so a cookie manager keeps the import,
     * read-only, and snapshot calls in one session.
     *
     * Every request runs under a timeout, and waits for its answer in short steps that look at
     * [indicator]: a blocking read cannot be interrupted, so cancelling would otherwise wait for an
     * instance that stalled mid-answer for as long as it stalls.
     */
    private class RdfArchitectClient(
        base: String,
        private val sessionId: String? = null,
        private val indicator: ProgressIndicator? = null,
    ) : Closeable {
        private val api = base.trimEnd('/') + "/api"
        private val http =
            HttpClient
                .newBuilder()
                .connectTimeout(PROBE_TIMEOUT)
                .cookieHandler(RdfArchitectCookies())
                .sslContext(CertificateManager.getInstance().sslContext)
                .build()

        /** Releases the client's selector thread and executor rather than waiting for a collection. */
        override fun close() = http.close()

        /** The workspaces of the session. */
        fun listWorkspaces(cancellable: Boolean = true): List<String> =
            JsonParser
                .parseString(
                    send(
                        HttpRequest.newBuilder(URI.create("$api/workspaces")).GET().build(),
                        if (cancellable) REQUEST_TIMEOUT else PROBE_TIMEOUT,
                        cancellable,
                    ).body(),
                ).asJsonArray
                .mapNotNull { entry ->
                    entry
                        .takeIf { it.isJsonObject }
                        ?.asJsonObject
                        ?.get("name")
                        ?.asString
                }

        /**
         * Imports the files as schemas of the workspace and waits for the import to finish.
         * RDFArchitect imports as a background job of the session: started with a POST, followed by
         * polling its status, which is handed to [onProgress] as it changes. Cancelling the
         * indicator cancels the job, which keeps the schemas imported so far.
         *
         * @return notes worth showing the user: prefix conflicts decided here, and what was stored
         *     but could not be carried over as the file had it
         */
        fun importSchemas(
            workspace: String,
            files: List<Path>,
            onProgress: (RdfArchitectImport.JobStatus) -> Unit = {},
        ): List<String> {
            val boundary = "----cimnotebook" + UUID.randomUUID().toString().replace("-", "")
            val ws = "$api/workspaces/${encode(workspace)}"
            val started =
                send(
                    HttpRequest
                        .newBuilder()
                        .uri(URI.create("$ws/schemas/content/imports"))
                        .header("Content-Type", "multipart/form-data; boundary=$boundary")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody(boundary, files)))
                        .build(),
                    UPLOAD_TIMEOUT,
                )
            val jobId =
                JsonParser
                    .parseString(started.body())
                    .asJsonObject
                    .get("jobId")
                    .asString
            val job = URI.create("$ws/imports/${encode(jobId)}")
            val deadline = System.nanoTime() + IMPORT_TIMEOUT.toNanos()
            val notes = mutableListOf<String>()
            var prefixesResolved = false
            var settled = false
            try {
                while (true) {
                    val status =
                        RdfArchitectImport.parse(send(HttpRequest.newBuilder(job).GET().build()).body())
                    settled = status.isSettled
                    onProgress(status)
                    when (status.state) {
                        "COMPLETED" -> {
                            val failed = RdfArchitectImport.failedFiles(status)
                            if (failed.isNotEmpty()) {
                                throw IOException("RDFArchitect could not parse: ${failed.joinToString(", ")}")
                            }
                            RdfArchitectImport
                                .uncarriedItems(status)
                                .mapTo(notes) { "stored, but not carried over as the file has it: $it" }
                            return notes
                        }

                        "FAILED", "CANCELLED" -> {
                            throw IOException(
                                "RDFArchitect import ${status.state.lowercase()}" +
                                    (status.errorMessage?.let { ": $it" } ?: ""),
                            )
                        }

                        // The app asks its user about clashing namespace prefixes; with no one to
                        // ask, answer with no decisions, which RDFArchitect resolves by keeping
                        // each prefix with the workspace (or the first file declaring it).
                        // Answered once: the job may still report waiting right after.
                        "AWAITING_PREFIX_RESOLUTION" -> {
                            if (!prefixesResolved) {
                                prefixesResolved = true
                                notes += RdfArchitectImport.defaultPrefixDecisions(status)
                                send(
                                    HttpRequest
                                        .newBuilder(URI.create("$job/prefix-resolutions"))
                                        .header("Content-Type", "application/json")
                                        .PUT(HttpRequest.BodyPublishers.ofString("[]"))
                                        .build(),
                                )
                            }
                        }
                    }
                    if (System.nanoTime() > deadline) {
                        throw IOException("RDFArchitect import did not finish in time")
                    }
                    indicator?.checkCanceled()
                    Thread.sleep(IMPORT_POLL_INTERVAL.toMillis())
                }
            } finally {
                // Given up on (cancelled, timed out, unreachable): stop the job rather than leave it
                // importing into a workspace nobody waits for. Not under the indicator, which may be
                // what got us here, but bounded by the request timeout all the same.
                if (!settled) {
                    runCatching { cancelImport(job) }
                }
            }
        }

        /**
         * Cancels an import job and waits, briefly, for its end: RDFArchitect finishes the file it is
         * at and only then stores what it has read, so until then nobody can tell what the import left.
         */
        private fun cancelImport(job: URI) {
            send(HttpRequest.newBuilder(job).DELETE().build(), PROBE_TIMEOUT, cancellable = false)
            val deadline = System.nanoTime() + PROBE_TIMEOUT.toNanos()
            while (System.nanoTime() < deadline) {
                val answer = send(HttpRequest.newBuilder(job).GET().build(), PROBE_TIMEOUT, cancellable = false)
                if (RdfArchitectImport.parse(answer.body()).isSettled) {
                    return
                }
                Thread.sleep(IMPORT_POLL_INTERVAL.toMillis())
            }
        }

        /** Marks the workspace read-only (DELETE on the readonly resource disables editing). */
        fun disableEditing(workspace: String) {
            send(
                HttpRequest
                    .newBuilder()
                    .uri(URI.create("$api/workspaces/${encode(workspace)}/readonly"))
                    .DELETE()
                    .build(),
            )
        }

        fun createSnapshot(workspace: String): String =
            send(
                HttpRequest
                    .newBuilder()
                    .uri(URI.create("$api/snapshots"))
                    .header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString(workspace))
                    .build(),
            ).body().trim()

        /**
         * Sends one request in the client's session, under [timeout], and while [cancellable]
         * gives up on it as soon as the indicator is cancelled.
         */
        private fun send(
            request: HttpRequest,
            timeout: Duration = REQUEST_TIMEOUT,
            cancellable: Boolean = true,
        ): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(request) { _, _ -> true }.timeout(timeout)
            if (sessionId != null) {
                // Work in the view's session, so the import lands where the user can see it.
                builder.header("Cookie", "RDFA_SESSION_ID=" + sessionId)
            }
            val pending = http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString())
            val response =
                try {
                    awaitAnswer(pending, cancellable)
                } catch (e: ExecutionException) {
                    throw (e.cause as? IOException) ?: IOException(e.cause?.message ?: e.message, e.cause)
                }
            if (response.statusCode() >= 400) {
                throw IOException(
                    "${request.method()} ${request.uri().path} → HTTP ${response.statusCode()}" +
                        response.body().take(200).let { if (it.isEmpty()) "" else " — $it" },
                )
            }
            return response
        }

        /** Waits for [pending] in short steps, cancelling it when the indicator is. */
        private fun awaitAnswer(
            pending: CompletableFuture<HttpResponse<String>>,
            cancellable: Boolean,
        ): HttpResponse<String> {
            while (true) {
                try {
                    return pending.get(CANCEL_CHECK_MS, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    if (cancellable && indicator?.isCanceled == true) {
                        pending.cancel(true)
                        indicator.checkCanceled()
                    }
                }
            }
        }

        private fun multipartBody(
            boundary: String,
            files: List<Path>,
        ): ByteArray {
            val out = ByteArrayOutputStream()

            fun write(s: String) = out.write(s.toByteArray(StandardCharsets.UTF_8))
            for (file in files) {
                write("--$boundary\r\n")
                write(
                    "Content-Disposition: form-data; name=\"files\"; " +
                        "filename=\"${file.fileName}\"\r\n",
                )
                write("Content-Type: application/octet-stream\r\n\r\n")
                out.write(Files.readAllBytes(file))
                write("\r\n")
            }
            write("--$boundary--\r\n")
            return out.toByteArray()
        }

        /**
         * Percent-encoding for a *path* segment: [URLEncoder] writes form encoding, where a space
         * is `+`, and a server percent-decodes a path segment — so `+` would stay a literal plus.
         */
        private fun encode(segment: String): String = URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20")
    }
}
