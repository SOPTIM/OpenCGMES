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

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.redhat.devtools.lsp4ij.LanguageServerFactory
import com.redhat.devtools.lsp4ij.client.LanguageClientImpl
import com.redhat.devtools.lsp4ij.server.ProcessStreamConnectionProvider
import de.soptim.opencgmes.cimnotebook.intellij.settings.CimnotebookSettings
import java.io.File
import java.nio.file.Files
import java.util.Properties

/**
 * Launches cimvocabcheck-lsp.jar as a subprocess and connects to it via stdio.
 *
 * JAR resolution order (same as the VS Code extension):
 *  1. Explicit path in Settings > Tools > CIMNotebook > Server JAR.
 *  2. cimvocabcheck-lsp.jar bundled inside this plugin (extracted to IntelliJ's
 *     system cache directory on first use, keyed by plugin version).
 */
class CimnotebookServerConnectionProvider : LanguageServerFactory {
    /**
     * Java arguments that make the language server trust the machine's certificates. The server
     * runs in its own JVM with its own store, so an RDFArchitect behind a company CA can work in
     * the tool window — which goes through the IDE's certificate manager — and still fail to load a
     * schema. Nothing is added when the user configured a truststore themselves; theirs wins.
     *
     * macOS has no equivalent that can be set safely from here: add the CA to the JDK's `cacerts`
     * or name a truststore in the Java arguments setting.
     *
     * Only done for an RDFArchitect reached over `https`, because on Linux this *replaces* the
     * JVM's trust store rather than adding to it: a distribution store that an administrator has
     * pruned would take HTTPS SPARQL endpoints down with it, for users who never opened
     * RDFArchitect at all. Windows-ROOT is additive in practice, but the same condition keeps the
     * two platforms explainable as one rule.
     */
    private fun systemTrustArgs(configured: List<String>): List<String> {
        if (configured.any { it.startsWith("-Djavax.net.ssl.trustStore") }) {
            return emptyList()
        }
        val instance = CimnotebookSettings.getInstance().rdfArchitectUrl.trim()
        if (!instance.startsWith("https://")) {
            return emptyList()
        }
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if (os.contains("win")) {
            return listOf("-Djavax.net.ssl.trustStoreType=Windows-ROOT")
        }
        // Distributions keep a Java view of the system store in sync with it, and on a stock
        // installation it is a superset of the JDK's own list.
        val systemJavaStores =
            listOf(
                // Debian, Ubuntu (ca-certificates-java)
                "/etc/ssl/certs/java/cacerts",
                // Fedora, RHEL
                "/etc/pki/java/cacerts",
            )
        if (os.contains("linux")) {
            val store = systemJavaStores.map(::File).firstOrNull(File::isFile)
            if (store != null) {
                return listOf(
                    "-Djavax.net.ssl.trustStore=" + store.path,
                    "-Djavax.net.ssl.trustStorePassword=changeit",
                )
            }
        }
        return emptyList()
    }

    override fun createLanguageClient(project: Project): LanguageClientImpl = CimnotebookLanguageClient(project)

    override fun createConnectionProvider(project: Project): ProcessStreamConnectionProvider {
        val settings = CimnotebookSettings.getInstance()
        val javaExe = resolveJavaExecutable(settings.javaExecutable)
        val jarPath = resolveServerJar(settings.serverJar)
        val extra =
            settings.javaArgs
                .trim()
                .splitToSequence("\\s+".toRegex())
                .filter(String::isNotBlank)
                .toList()
        val cmd = listOf(javaExe) + systemTrustArgs(extra) + extra + listOf("-jar", jarPath)
        val workDir = project.basePath

        // ProcessStreamConnectionProvider is abstract in LSP4IJ 0.7+; subclass it inline.
        // IMPORTANT: populate the command list with setCommands(...), NOT by overriding
        // getCommands(). LSP4IJ's start() reads the private `commands` FIELD directly, so an
        // overridden getter leaves the field empty and start() throws
        // "Unable to start language server" — while toString() (which uses the getter) still
        // prints the correct command, making the failure look inexplicable.
        return object : ProcessStreamConnectionProvider() {
            init {
                setCommands(cmd)
                setWorkingDirectory(workDir)
            }
        }
    }

    // -------------------------------------------------------------------------

    /**
     * Resolves the java executable to use for launching the LSP server.
     *
     * Resolution order:
     *  1. Explicit value from Settings > Tools > CIMNotebook > Java executable.
     *  2. IntelliJ's own bundled JBR — `java.home` points to the JRE running the
     *     current IDE process. The plugin requires IntelliJ 2024.2+ (build 242),
     *     whose bundled JBR is Java 21+; earlier IDEs bundle JBR 17, which cannot
     *     run the Java 21 server. We still verify the running JBR is >= 21 and
     *     skip it if not, rather than launch a server that would die with
     *     UnsupportedClassVersionError.
     *  3. Bare `"java"` as a last resort (relies on the system PATH).
     */
    private fun resolveJavaExecutable(configured: String): String {
        if (configured.isNotBlank()) return configured.trim()

        val javaHome = System.getProperty("java.home") ?: ""
        if (javaHome.isNotBlank() && runtimeJavaMajor() >= MIN_JAVA_VERSION) {
            val isWindows = System.getProperty("os.name", "").lowercase().contains("win")
            val javaBin = File(javaHome, "bin/java${if (isWindows) ".exe" else ""}")
            if (javaBin.canExecute()) return javaBin.absolutePath
        }

        return "java"
    }

    /** Major version of the JVM running the current IDE (e.g. 21), or 0 if unknown. */
    private fun runtimeJavaMajor(): Int {
        // "21"/"17" on modern JDKs; "1.8" style on legacy JDKs (treated as < 21).
        val version =
            (System.getProperty("java.specification.version") ?: return 0)
                .removePrefix("1.")
        return version.substringBefore('.').toIntOrNull() ?: 0
    }

    private fun resolveServerJar(configured: String): String {
        // 1. Explicit user setting.
        if (configured.isNotBlank()) {
            val f = File(configured)
            if (f.exists()) return f.absolutePath
            throw IllegalStateException(
                "CIMNotebook: configured server JAR not found: $configured\n" +
                    "Check Settings > Tools > CIMNotebook > Server JAR.",
            )
        }

        // 2. Extract the bundled resource to IntelliJ's system cache.
        val version = pluginVersion()
        val cacheDir = File(PathManager.getSystemPath(), "cimnotebook")
        val cached = File(cacheDir, "cimvocabcheck-lsp-$version.jar")
        if (!cached.exists()) {
            val stream =
                javaClass.classLoader.getResourceAsStream("server/cimvocabcheck-lsp.jar")
                    ?: throw IllegalStateException(
                        "CIMNotebook: cimvocabcheck-lsp.jar not found in plugin resources.\n" +
                            "Either set a path in Settings > Tools > CIMNotebook > Server JAR, " +
                            "or reinstall the plugin.",
                    )
            Files.createDirectories(cacheDir.toPath())
            stream.use { input -> cached.outputStream().use { input.copyTo(it) } }
        }
        return cached.absolutePath
    }

    /**
     * Plugin version, read from a build-time-generated classpath resource. This avoids
     * the IntelliJ plugin-manager APIs (`PluginManagerCore.getPlugin`,
     * `PluginManager.findEnabledPlugin`), which are internal and/or removed across
     * supported IDE versions. Used only to key the extracted server-JAR cache.
     */
    private fun pluginVersion(): String =
        javaClass.classLoader
            .getResourceAsStream("cimnotebook-plugin.properties")
            ?.use { stream ->
                Properties().apply { load(stream) }.getProperty("version")
            }?.takeIf { it.isNotBlank() } ?: "unknown"

    companion object {
        /** The bundled language server is compiled for Java 21. */
        private const val MIN_JAVA_VERSION = 21
    }
}
