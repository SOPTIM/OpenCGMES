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

import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import de.soptim.opencgmes.cimnotebook.intellij.RdfArchitectSessionBridge.CONNECTION_KEY
import de.soptim.opencgmes.cimnotebook.intellij.RdfArchitectSessionBridge.Connection
import de.soptim.opencgmes.cimnotebook.intellij.settings.CimnotebookSettings
import org.eclipse.lsp4j.ExecuteCommandParams
import org.eclipse.lsp4j.services.LanguageServer
import org.eclipse.lsp4j.services.WorkspaceService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture

/** Which RDFArchitect session is connected when the configured address changes. */
class RdfArchitectSessionBridgeTest {
    private val settings = CimnotebookSettings()
    private val userData = HashMap<Any?, Any?>()
    private val project =
        stub<Project> { method, args ->
            when (method) {
                "getUserData" -> userData[args[0]]
                "putUserData" -> userData.put(args[0], args[1]).let { null }
                else -> null
            }
        }

    @BeforeEach
    fun provideTheSettings() =
        ApplicationManager.setApplication(
            stub<Application> { method, args -> settings.takeIf { method == "getService" && args[0] == settings.javaClass } },
        )

    @AfterEach
    fun leaveNoApplicationToOtherTests() = ApplicationManager.setApplication(null)

    @Test
    fun `a restarted server is handed no session of an address used before`() {
        userData[CONNECTION_KEY] = Connection("http://localhost:3000", "abc")
        settings.rdfArchitectUrl = "http://localhost:3000/"
        assertEquals(listOf(listOf("http://localhost:3000", "abc")), handedToARestartedServer())
        settings.rdfArchitectUrl = "http://localhost:4000"
        assertEquals(emptyList<Any>(), handedToARestartedServer())
        settings.rdfArchitectUrl = ""
        assertEquals(emptyList<Any>(), handedToARestartedServer())
        // Back at the first address, its session is still the one the view has.
        settings.rdfArchitectUrl = "http://localhost:3000"
        assertEquals(listOf(listOf("http://localhost:3000", "abc")), handedToARestartedServer())
    }

    @Test
    fun `a view still showing the previous instance does not connect it again`() {
        for (configured in listOf("http://localhost:4000", "")) {
            settings.rdfArchitectUrl = configured
            RdfArchitectSessionBridge.connect(project, "http://localhost:3000", "abc")
            assertEquals(emptyMap<Any?, Any?>(), userData)
        }
    }

    /** The arguments of every command a server that has just started receives. */
    private fun handedToARestartedServer(): List<List<Any>> {
        val commands = mutableListOf<List<Any>>()
        val workspace =
            stub<WorkspaceService> { _, args ->
                commands += (args[0] as ExecuteCommandParams).arguments
                CompletableFuture.completedFuture<Any>(null)
            }
        RdfArchitectSessionBridge.resend(project, stub<LanguageServer> { _, _ -> workspace })
        return commands
    }

    private inline fun <reified T> stub(crossinline answer: (method: String, args: Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            answer(method.name, args ?: emptyArray())
        } as T
}
