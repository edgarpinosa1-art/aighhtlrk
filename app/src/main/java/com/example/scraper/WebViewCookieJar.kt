package com.example.scraper

import android.webkit.CookieManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

class WebViewCookieJar : CookieJar {
    private val cookieManager: CookieManager? by lazy {
        runCatching { CookieManager.getInstance() }.getOrNull()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val manager = cookieManager ?: return
        val urlString = url.toString()
        cookies.forEach { cookie ->
            runCatching { manager.setCookie(urlString, cookie.toString()) }
        }
        runCatching { manager.flush() }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val manager = cookieManager ?: return emptyList()
        val rawCookieHeader = runCatching { manager.getCookie(url.toString()) }.getOrNull()
            ?: return emptyList()
        if (rawCookieHeader.isBlank()) return emptyList()

        return rawCookieHeader.split(";")
            .mapNotNull { part ->
                val trimmed = part.trim()
                val eqIdx = trimmed.indexOf('=')
                if (eqIdx <= 0) return@mapNotNull null
                val name = trimmed.substring(0, eqIdx).trim()
                val value = trimmed.substring(eqIdx + 1).trim()
                Cookie.Builder()
                    .name(name)
                    .value(value)
                    .domain(url.host)
                    .path("/")
                    .build()
            }
    }
}
