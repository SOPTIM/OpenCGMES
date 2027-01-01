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

import java.net.CookieHandler
import java.net.CookieManager
import java.net.URI

/**
 * A [CookieManager] that keeps a `Secure` cookie an instance set over plain `http`.
 *
 * An RDFArchitect set up for embedding marks its session cookie `Secure`, also on
 * `http://localhost`, where browsers accept it. A cookie manager never sends a `Secure` cookie back
 * over `http`, so every request after the first would land in a new, empty session — an import
 * started in one would be polled in another. The instance sent it over `http` itself; it is kept
 * for that same scheme, and still scoped by the manager to the host that set it. A cookie set over
 * `https` keeps its `Secure` attribute.
 */
internal class RdfArchitectCookies : CookieHandler() {
    private val cookies = CookieManager()

    override fun get(
        uri: URI,
        requestHeaders: Map<String, List<String>>,
    ): Map<String, List<String>> = cookies.get(uri, requestHeaders)

    override fun put(
        uri: URI,
        responseHeaders: Map<String, List<String>>,
    ) {
        if (!uri.scheme.equals("http", ignoreCase = true)) {
            cookies.put(uri, responseHeaders)
            return
        }
        cookies.put(
            uri,
            responseHeaders.mapValues { (name, values) ->
                if (name != null && name.lowercase().startsWith("set-cookie")) {
                    values.map { SECURE.replace(it, "") }
                } else {
                    values
                }
            },
        )
    }

    private companion object {
        val SECURE = Regex(";\\s*secure\\s*(?=;|$)", RegexOption.IGNORE_CASE)
    }
}
