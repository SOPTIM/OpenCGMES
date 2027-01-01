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

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * The strings the RDFArchitect integration agrees on with RDFArchitect itself and with the language
 * server: the deep links it builds, the workspace names it constructs, and the header it reads back
 * out of a generated definition document.
 */
class RdfArchitectLinkTest {
    @Test
    fun `a term is addressed through the class parameter`() {
        assertEquals(
            "http://localhost:3000/mainpage?class=http%3A%2F%2Fiec.ch%2FTC57%2FCIM100%23ACLineSegment",
            RdfArchitectToolWindowFactory.termDeepLink(
                "http://localhost:3000",
                "http://iec.ch/TC57/CIM100#ACLineSegment",
            ),
        )
    }

    @Test
    fun `the workspace and schema pin the profile a term opens in`() {
        val url =
            RdfArchitectToolWindowFactory.termDeepLink(
                "http://localhost:3000/",
                "urn:x#T",
                "cgmes-3.0",
                "EQ profile",
            )
        assertEquals(
            "http://localhost:3000/mainpage?workspace=cgmes-3.0&schema=EQ+profile&class=urn%3Ax%23T",
            url,
        )
    }

    @Test
    fun `what is not known is left out rather than sent empty`() {
        val url = RdfArchitectToolWindowFactory.termDeepLink("http://host:3000", "urn:x#T", null, "")
        assertEquals("http://host:3000/mainpage?class=urn%3Ax%23T", url)
    }

    @Test
    fun `a term of a snapshot opens through a snapshot link, which loads it first`() {
        // RDFArchitect 2.0 loads /?snapshot= into the session and then opens the parameters it
        // carries; the language server read the snapshot in a session of its own.
        val url =
            RdfArchitectToolWindowFactory.termDeepLink("http://host:3000", "urn:x#T", null, "EQ", "tok")
        assertEquals("http://host:3000/?snapshot=tok&schema=EQ&class=urn%3Ax%23T", url)
    }

    @Test
    fun `a snapshot link names the workspace the snapshot loads as`() {
        val link =
            RdfArchitectSchemaHandoff.workspaceLink(
                "http://host:3000/",
                "grid-model",
                "ffPKWuq2hw8WKBRn5VwEOA",
                null,
            )
        assertEquals(
            "http://host:3000/?snapshot=ffPKWuq2hw8WKBRn5VwEOA" +
                "&workspace=SNAPSHOT_grid-model_ffPKWuq2hw8WKBRn5VwEOA",
            link,
        )
    }

    @Test
    fun `a workspace sent into the connected session is opened by name`() {
        val link = RdfArchitectSchemaHandoff.workspaceLink("http://host:3000", "grid-model", null, null)
        assertEquals("http://host:3000/mainpage?workspace=grid-model", link)
    }

    @Test
    fun `a term the import should land on rides along`() {
        val link =
            RdfArchitectSchemaHandoff.workspaceLink("http://host:3000", "grid", null, "urn:x#T")
        assertTrue(link.endsWith("&class=urn%3Ax%23T"), link)
    }

    @Test
    fun `the workspace is named after the config file's directory`() {
        assertEquals(
            "grid-model",
            RdfArchitectSchemaHandoff.workspaceNameFor("/home/u/grid-model/opencgmes.jsonc"),
        )
    }

    @Test
    fun `a name RDFArchitect would not accept is sanitised`() {
        assertEquals(
            "my_grid__2026_",
            RdfArchitectSchemaHandoff.workspaceNameFor("/home/u/my grid (2026)/opencgmes.jsonc"),
        )
    }

    @Test
    fun `a path with no directory falls back to a fixed name`() {
        assertEquals("cimnotebook", RdfArchitectSchemaHandoff.workspaceNameFor("opencgmes.jsonc"))
    }

    @Test
    fun `a relative path falls back to the same name the VS Code extension uses`() {
        // The parent of "./opencgmes.jsonc" is ".", which is a legal workspace name and a useless
        // one — and the two editors must not disagree about what a workspace is called.
        assertEquals("cimnotebook", RdfArchitectSchemaHandoff.workspaceNameFor("./opencgmes.jsonc"))
        assertEquals("cimnotebook", RdfArchitectSchemaHandoff.workspaceNameFor("../opencgmes.jsonc"))
    }

    /** A link path as LSP4IJ hands it to the file system: authority, payload, profile, name. */
    private fun linkPath(
        directive: String,
        profile: String = "CoreEquipment-EU",
    ) = "term/" + Base64.getUrlEncoder().withoutPadding().encodeToString(directive.toByteArray()) + "/$profile/T"

    @Test
    fun `a term link is read as the language server encodes it`() {
        val fields =
            RdfArchitectDefinitionOpener.fieldsOfLink(
                linkPath(
                    "class=urn%3Ax%23T base=http%3A%2F%2Fhost%3A3000 workspace=cgmes-3.0 schema=EQ%20profile " +
                        "snapshot=tok",
                ),
            )!!
        assertEquals("urn:x#T", fields["class"])
        assertEquals("http://host:3000", fields["base"])
        assertEquals("cgmes-3.0", fields["workspace"])
        // Percent-encoded because a schema is named after the file it was imported from.
        assertEquals("EQ profile", fields["schema"])
        assertEquals("tok", fields["snapshot"])
    }

    @Test
    fun `a link naming only the term is enough`() {
        val fields = RdfArchitectDefinitionOpener.fieldsOfLink(linkPath("class=urn%3Ax%23T"))!!
        assertEquals("urn:x#T", fields["class"])
        assertNull(fields["base"])
    }

    @Test
    fun `anything that does not name a term is not a link`() {
        assertNull(RdfArchitectDefinitionOpener.fieldsOfLink(linkPath("base=http%3A%2F%2Fhost")))
        assertNull(RdfArchitectDefinitionOpener.fieldsOfLink("term/not base64!/EQ/T"))
        assertNull(RdfArchitectDefinitionOpener.fieldsOfLink(""))
    }

    @Test
    fun `the declarations of a term in several profiles are told apart by the profile`() {
        // LSP4IJ lists each as the first word of the file's text and, in brackets, the file's name.
        val files = RdfArchitectTermFileSystem()
        val paths =
            listOf("CoreEquipment-EU-3.0", "Operation-EU-3.0").map { linkPath("class=urn%3Ax%23T schema=$it", it) }
        val declarations = paths.map { files.findFileByPath(it)!! }
        assertEquals(listOf("CoreEquipment-EU-3.0", "Operation-EU-3.0"), declarations.map { it.name })
        // The path, which the opener reads the term and its schema from, stays the link's.
        assertEquals(paths, declarations.map { it.path })
    }

    @Test
    fun `a session is dropped only when the instance answers with another`() {
        val bridge = RdfArchitectSessionBridge
        assertEquals(RdfArchitectSessionBridge.SessionState.ALIVE, bridge.sessionVerdict(200, """{"id":"abc"}""", "abc"))
        // RDFArchitect gives a request whose session it does not know a new one.
        assertEquals(RdfArchitectSessionBridge.SessionState.GONE, bridge.sessionVerdict(200, """{"id":"new"}""", "abc"))
        // An outage, a server error, a proxy page: none of them means the session is gone.
        assertEquals(RdfArchitectSessionBridge.SessionState.UNKNOWN, bridge.sessionVerdict(503, "", "abc"))
        assertEquals(RdfArchitectSessionBridge.SessionState.UNKNOWN, bridge.sessionVerdict(200, "<html>", "abc"))
        assertEquals(RdfArchitectSessionBridge.SessionState.UNKNOWN, bridge.sessionVerdict(200, """{"id":""}""", "abc"))
    }

    @Test
    fun `only pages of the configured instance report its session`() {
        val base = "http://localhost:3000/"
        assertTrue(RdfArchitectInstance.isPageOf(base, "http://localhost:3000"))
        assertTrue(RdfArchitectInstance.isPageOf(base, "http://localhost:3000/mainpage?class=urn%3Ax"))
        assertTrue(RdfArchitectInstance.isPageOf(base, "http://localhost:3000/?workspace=grid"))
        // A term link can take the view to the instance a config names instead.
        assertFalse(RdfArchitectInstance.isPageOf(base, "https://other:3000/mainpage?class=x"))
        assertFalse(RdfArchitectInstance.isPageOf(base, "http://localhost:30001/"))
        assertFalse(RdfArchitectInstance.isPageOf("https://host/rdfa", "https://host/rdfa-other/"))
        assertFalse(RdfArchitectInstance.isPageOf(base, null))
    }

    @Test
    fun `an origin is spelled the way the browser reports it`() {
        assertEquals("http://localhost:3000", RdfArchitectInstance.originOf("http://localhost:3000/rdfa/"))
        assertEquals("https://host", RdfArchitectInstance.originOf("https://HOST:443/x"))
        assertEquals("http://host", RdfArchitectInstance.originOf("http://host:80"))
        assertNull(RdfArchitectInstance.originOf("not a url"))
    }

    @Test
    fun `a Secure cookie set over http comes back, one set over https never goes over http`() {
        val secure = mapOf("Set-Cookie" to listOf("RDFA_SESSION_ID=abc; Path=/; Secure; SameSite=None"))
        val local = RdfArchitectCookies()
        local.put(java.net.URI("http://localhost:3000/api/session"), secure)
        assertEquals(
            listOf("RDFA_SESSION_ID=abc"),
            local.get(java.net.URI("http://localhost:3000/api/workspaces"), emptyMap())["Cookie"],
        )
        val hosted = RdfArchitectCookies()
        hosted.put(java.net.URI("https://host/api/session"), secure)
        assertTrue(hosted.get(java.net.URI("http://host/api/workspaces"), emptyMap())["Cookie"].isNullOrEmpty())
    }

    @Test
    fun `a term's local name is what a chooser shows`() {
        assertEquals(
            "ACLineSegment",
            RdfArchitectTermLinks.localNameOf("http://iec.ch/TC57/CIM100#ACLineSegment"),
        )
        assertEquals("Breaker", RdfArchitectTermLinks.localNameOf("http://example.org/t/Breaker"))
        assertEquals("ACLineSegment", RdfArchitectTermLinks.localNameOf("ACLineSegment"))
    }
}
