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

import java.net.URI

/**
 * Which RDFArchitect instance a page of the tool window belongs to.
 *
 * A session id is a credential for one instance, and the view can be taken to another one — a term
 * link names the instance its schema comes from, which need not be the configured one. Its session
 * reported under the configured URL would be sent there.
 */
internal object RdfArchitectInstance {
    /** Whether [pageUrl] is a page of the instance rooted at [base]. */
    fun isPageOf(
        base: String,
        pageUrl: String?,
    ): Boolean {
        if (pageUrl == null) {
            return false
        }
        val root = base.trim().trimEnd('/')
        return pageUrl == root || listOf('/', '?', '#').any { pageUrl.startsWith(root + it) }
    }

    /**
     * The origin of [url] as a browser's `location.origin` spells it — lower case, without the
     * scheme's default port — or null when it is not an absolute URL.
     */
    fun originOf(url: String): String? =
        runCatching {
            val uri = URI(url.trim())
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            val defaultPort = if (scheme == "https") 443 else 80
            val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
            "$scheme://$host$port"
        }.getOrNull()
}
