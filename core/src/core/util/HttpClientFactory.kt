/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.core.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

/** Timeout profile for [createHttpClient]. */
enum class HttpClientProfile {
    /** Short requests, 5 s all timeouts (IP lookup, etc.). */
    FAST,
    /**
     * REST API, connect 5 s / socket 10 s (mihomo control plane).
     * No default request timeout: this profile also carries the long-lived
     * streaming endpoints (`/logs`, `/traffic`), which a finite whole-request
     * timeout would kill mid-stream. Callers doing plain request/response
     * work should pass [createHttpClient]'s `requestTimeoutMillis` (or set a
     * per-request timeout) so a slow-drip server cannot hang them forever.
     */
    API,
    /** Large file download, connect 15 s / socket 60 s / request 60 min. */
    DOWNLOAD,
}

/**
 * Shared [HttpClient] factory that eliminates duplicated OkHttp + Ktor plugin
 * configuration across the codebase.
 *
 * @param profile timeout preset
 * @param json JSON instance for ContentNegotiation (ignored when [installContentNegotiation] is false)
 * @param installContentNegotiation whether to install the Ktor ContentNegotiation plugin
 * @param userAgent optional User-Agent header applied to requests that do not
 *   already carry one
 * @param followRedirects whether to follow HTTP redirects (default true)
 * @param requestTimeoutMillis whole-request timeout override; `null` keeps the
 *   profile default. Pass [HttpTimeout.INFINITE_TIMEOUT_MS] to disable.
 *
 * The caller owns the returned client and must [HttpClient.close] it when done;
 * leaked clients keep OkHttp dispatcher/connection-pool threads alive.
 */
fun createHttpClient(
    profile: HttpClientProfile,
    json: Json = Json {
        ignoreUnknownKeys = true
        // 服务端可能返回显式 null（如 MyProbe 的 buy_date），按默认值宽容处理，避免反序列化崩溃
        coerceInputValues = true
        explicitNulls = false
    },
    installContentNegotiation: Boolean = true,
    userAgent: String? = null,
    followRedirects: Boolean = true,
    requestTimeoutMillis: Long? = null,
): HttpClient = HttpClient(OkHttp) {
    install(HttpTimeout) {
        when (profile) {
            HttpClientProfile.FAST -> {
                this.requestTimeoutMillis = 5_000
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 5_000
            }
            HttpClientProfile.API -> {
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 10_000
            }
            HttpClientProfile.DOWNLOAD -> {
                // Generous whole-request bound: large APKs on slow links must
                // not be killed, but a server dripping one byte per socket
                // window must not hang the download forever either.
                this.requestTimeoutMillis = 60 * 60 * 1_000L
                connectTimeoutMillis = 15_000
                socketTimeoutMillis = 60_000
            }
        }
        if (requestTimeoutMillis != null) {
            this.requestTimeoutMillis = requestTimeoutMillis
        }
    }
    if (installContentNegotiation) {
        install(ContentNegotiation) { json(json) }
    }
    this@HttpClient.followRedirects = followRedirects
    if (userAgent != null) {
        defaultRequest {
            // Only fill in when the request itself did not set a User-Agent,
            // otherwise the wire request carries two UA headers.
            if (!headers.contains(HttpHeaders.UserAgent)) {
                headers.append(HttpHeaders.UserAgent, userAgent)
            }
        }
    }
}
