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

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import de.soptim.opencgmes.cimnotebook.intellij.settings.CimnotebookSettings
import java.awt.BorderLayout
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.swing.JPanel

/**
 * "RDFArchitect" tool window: embeds the RDFArchitect instance configured in
 * Settings → Tools → CIMNotebook via JCEF. RDFArchitect is a separately deployed web application
 * (local docker-compose or a hosted instance) — the plugin does not bundle or launch it.
 *
 * Fallbacks, in order: no URL configured → placeholder linking to the settings page; JCEF not
 * supported by the IDE runtime → placeholder linking to the external browser.
 */
class RdfArchitectToolWindowFactory :
    ToolWindowFactory,
    DumbAware {
    override fun createToolWindowContent(
        project: Project,
        toolWindow: ToolWindow,
    ) {
        // The platform calls this once per tool window: an exception here — such as JCEF's classes
        // failing to load in RdfArchitectPanel — leaves it empty until the IDE restarts.
        if (!jcefClassesAvailable()) {
            LOG.warn("JCEF classes are not available to CIMNotebook; is the Web Browser (JCEF) plugin disabled?")
            toolWindow.contentManager.addContent(
                ContentFactory.getInstance().createContent(jcefMissing(), "", false),
            )
            return
        }
        val panel = RdfArchitectPanel(project, toolWindow)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(
            listOf(
                SendSchemaToRdfArchitectAction(),
                ReconnectSessionAction(panel),
                ReloadAction(panel),
                OpenInBrowserAction(),
            ),
        )
        // Asking the instance whether the remembered session is still there is a network call, and
        // this runs on the EDT — an instance that is down would otherwise freeze the IDE for as
        // long as the probe takes.
        ApplicationManager.getApplication().executeOnPooledThread {
            RdfArchitectSessionBridge.restore(project)
        }

        // Opening the tool window is the moment to notice that RDFArchitect has no schema of this
        // project yet, or an outdated one. A term the user was navigating to is picked up so the
        // import can land there (see OpenInRdfArchitectAction).
        configuredUrl()?.let { base ->
            val termIri = project.getUserData(PENDING_TERM_KEY)
            project.putUserData(PENDING_TERM_KEY, null)
            RdfArchitectSchemaHandoff.offerIfNeeded(project, base, termIri)
        }

        // Re-check the configured URL whenever the tool window is shown, so configuring or
        // changing it in settings takes effect without restarting the IDE.
        project.messageBus.connect(toolWindow.disposable).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun toolWindowShown(shown: ToolWindow) {
                    if (shown.id == toolWindow.id) {
                        panel.refresh()
                    }
                }
            },
        )
        panel.refresh()
    }

    private class ReloadAction(
        private val panel: RdfArchitectPanel,
    ) : AnAction("Reload", "Reload RDFArchitect", AllIcons.Actions.Refresh) {
        override fun actionPerformed(e: AnActionEvent) = panel.reload()
    }

    /** Drops the connection and reloads, which makes the view report its session again. */
    private class ReconnectSessionAction(
        private val panel: RdfArchitectPanel,
    ) : AnAction(
            "Reconnect Session",
            "Read the RDFArchitect session of this view again, e.g. after restarting the instance",
            AllIcons.Actions.Refresh,
        ) {
        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project ?: return
            // Off the EDT: forgetting the session writes to the password safe and waits for the
            // language server. The reload follows only then, so that the disconnect cannot reach
            // the server after the session the reloaded view reports.
            ApplicationManager.getApplication().executeOnPooledThread {
                RdfArchitectSessionBridge.disconnect(project)
                ApplicationManager.getApplication().invokeLater({ panel.reload() }, project.disposed)
            }
        }
    }

    private class OpenInBrowserAction :
        AnAction(
            "Open in Browser",
            "Open RDFArchitect in the system browser",
            AllIcons.Nodes.PpWeb,
        ) {
        override fun actionPerformed(e: AnActionEvent) {
            configuredUrl()?.let { BrowserUtil.browse(it) }
        }
    }

    /** Shown instead of the browser when the IDE's JCEF plugin is disabled or missing. */
    private fun jcefMissing(): javax.swing.JComponent {
        val panel = JBPanelWithEmptyText()
        panel.emptyText.text = "The embedded browser (JCEF) is not available."
        panel.emptyText.appendLine("Enable the bundled \"Web Browser (JCEF)\" plugin and restart the IDE.")
        return panel
    }

    companion object {
        private val LOG = Logger.getInstance(RdfArchitectToolWindowFactory::class.java)

        /**
         * Whether JCEF's classes can be loaded by this plugin. Since 2025.3 they belong to a
         * bundled plugin of their own (see the optional dependency in plugin.xml), which the user
         * can disable.
         */
        private fun jcefClassesAvailable(): Boolean =
            try {
                Class.forName("com.intellij.ui.jcef.JBCefBrowser", false, RdfArchitectToolWindowFactory::class.java.classLoader)
                true
            } catch (_: ClassNotFoundException) {
                false
            } catch (_: LinkageError) {
                false
            }

        /**
         * The term a deep link is heading for, set before the tool window is opened so a first-time
         * schema import can land on it. Read and cleared when the tool window content is created.
         */
        val PENDING_TERM_KEY: Key<String> = Key.create("cimnotebook.rdfArchitect.pendingTerm")

        /** The instance root of a URL the view may have been navigated to. */
        fun baseOf(url: String): String = configuredUrl()?.trimEnd('/') ?: url.trimEnd('/')

        /**
         * RDFArchitect's deep link for a term. Every kind of term uses the `class` parameter: a
         * class opens itself, an attribute, association or enum entry opens the class declaring it.
         *
         * [workspace] and [schema] narrow the lookup — a term is routinely declared in several
         * profiles, and without them RDFArchitect opens whichever schema it finds it in first. With
         * a [snapshot], the link is a snapshot link (`/?snapshot=`), which RDFArchitect 2.0 loads
         * into the session before opening the same parameters: the language server read the
         * snapshot in a session of its own, and the tool window's may never have loaded it.
         */
        fun termDeepLink(
            base: String,
            iri: String,
            workspace: String? = null,
            schema: String? = null,
            snapshot: String? = null,
        ): String {
            val url = StringBuilder(base.trimEnd('/'))
            if (snapshot.isNullOrBlank()) {
                url.append("/mainpage?")
            } else {
                url.append("/?snapshot=").append(encode(snapshot)).append('&')
            }
            workspace?.takeIf { it.isNotBlank() }?.let { url.append("workspace=").append(encode(it)).append('&') }
            schema?.takeIf { it.isNotBlank() }?.let { url.append("schema=").append(encode(it)).append('&') }
            url.append("class=").append(encode(iri))
            return url.toString()
        }

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

        /** The configured RDFArchitect base URL, or null when unset. */
        fun configuredUrl(): String? =
            CimnotebookSettings
                .getInstance()
                .rdfArchitectUrl
                .trim()
                .ifEmpty { null }

        /**
         * Opens [url] in the RDFArchitect tool window, falling back to the system browser when
         * the tool window (or JCEF) is unavailable.
         */
        fun openUrl(
            project: Project,
            url: String,
        ) {
            val toolWindow =
                ToolWindowManager
                    .getInstance(project)
                    .getToolWindow(OpenRdfArchitectAction.TOOL_WINDOW_ID)
            if (toolWindow == null) {
                BrowserUtil.browse(url)
                return
            }
            toolWindow.activate {
                val panel =
                    toolWindow.contentManager.contents
                        .firstOrNull()
                        ?.component as? RdfArchitectPanel
                if (panel != null) {
                    panel.openUrl(url)
                } else {
                    LOG.warn("RDFArchitect tool window has no browser; opening $url in the system browser")
                    BrowserUtil.browse(url)
                }
            }
        }
    }
}

/**
 * Tool window content: a JCEF browser on the configured URL, or an explanatory placeholder when
 * no URL is configured / JCEF is unavailable.
 */
class RdfArchitectPanel(
    private val project: Project,
    private val toolWindow: ToolWindow,
) : JPanel(BorderLayout()) {
    private var browser: JBCefBrowser? = null
    private var shownUrl: String? = null
    private var loadedUrl: String? = null

    /** (Re)builds the content if the configured URL changed since the last refresh. */
    fun refresh() {
        val url = RdfArchitectToolWindowFactory.configuredUrl()
        if (url == shownUrl && componentCount > 0) {
            return
        }
        shownUrl = url
        removeAll()
        when {
            url == null -> add(placeholder(), BorderLayout.CENTER)
            !JBCefApp.isSupported() -> add(jcefUnsupported(url), BorderLayout.CENTER)
            else -> add(browserComponent(url), BorderLayout.CENTER)
        }
        revalidate()
        repaint()
    }

    /**
     * The browser the panel is actually showing.
     *
     * Clearing the instance URL swaps the browser out for the placeholder but keeps it around, so
     * that configuring a URL again reuses it. Until then it is not on screen, and navigating it
     * would be an invisible no-op where the caller expects to see the page — so as far as everyone
     * else is concerned, there is no browser.
     */
    private val visibleBrowser: JBCefBrowser?
        get() = if (shownUrl != null) browser else null

    /** Reloads the embedded page (no-op when the placeholder is showing). */
    fun reload() {
        refresh()
        visibleBrowser?.cefBrowser?.reload()
    }

    /**
     * Navigates the embedded browser to [url] (e.g. a class deep link), falling back to the
     * system browser when JCEF is unavailable or no instance is configured.
     */
    fun openUrl(url: String) {
        refresh()
        val embedded = visibleBrowser
        if (embedded != null) {
            load(embedded, url)
        } else {
            BrowserUtil.browse(url)
        }
    }

    private fun browserComponent(url: String): javax.swing.JComponent {
        val existing = browser
        if (existing != null) {
            load(existing, url)
            return existing.component
        }
        val created = JBCefBrowser.createBuilder().setUrl(url).build()
        Disposer.register(toolWindow.disposable, created)
        // The tool window is our own browser, so its RDFArchitect session can be read directly and
        // handed to the language server — that is what makes live workspaces readable.
        // baseOf() reads the configured instance, so the bridge follows a changed setting: the
        // browser is reused across a URL change and would otherwise keep reporting the old one.
        RdfArchitectSessionBridge.attach(project, created) { RdfArchitectToolWindowFactory.baseOf(url) }
        browser = created
        loadedUrl = url
        return created.component
    }

    /** Loads [url] also when it was loaded last, which [JBCefBrowser.loadURL] ignores since 2025.3. */
    private fun load(
        target: JBCefBrowser,
        url: String,
    ) {
        if (url == loadedUrl) target.cefBrowser.loadURL(url) else target.loadURL(url)
        loadedUrl = url
    }

    private fun placeholder(): javax.swing.JComponent {
        val panel = JBPanelWithEmptyText()
        panel.emptyText.appendLine("No RDFArchitect instance configured.")
        panel.emptyText.appendLine(
            "Set the RDFArchitect URL in Settings",
            SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES,
        ) {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, "CIMNotebook")
        }
        return panel
    }

    private fun jcefUnsupported(url: String): javax.swing.JComponent {
        val panel = JBPanelWithEmptyText()
        panel.emptyText.appendLine("The IDE runtime does not support the embedded browser (JCEF).")
        panel.emptyText.appendLine(
            "Open RDFArchitect in the system browser",
            SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES,
        ) {
            BrowserUtil.browse(url)
        }
        return panel
    }
}
