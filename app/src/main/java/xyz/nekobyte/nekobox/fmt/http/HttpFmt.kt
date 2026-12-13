package xyz.nekobyte.nekobox.fmt.http

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import xyz.nekobyte.nekobox.fmt.v2ray.applyStandardEch
import xyz.nekobyte.nekobox.fmt.v2ray.isTLS
import xyz.nekobyte.nekobox.fmt.v2ray.setTLS
import xyz.nekobyte.nekobox.ktx.urlSafe

fun parseHttp(link: String): HttpBean {
    val httpUrl = link.toHttpUrlOrNull() ?: error("Invalid http(s) link")

    if (httpUrl.encodedPath != "/") error("Not http proxy")

    return HttpBean().apply {
        serverAddress = httpUrl.host
        serverPort = httpUrl.port
        username = httpUrl.username
        password = httpUrl.password
        sni = httpUrl.queryParameter("sni")
        name = httpUrl.fragment
        setTLS(httpUrl.scheme == "https")
        applyStandardEch(httpUrl)
    }
}

fun HttpBean.toUri(): String {
    val builder = HttpUrl.Builder().scheme(if (isTLS()) "https" else "http").host(serverAddress!!)

    if (serverPort in 1..65535) {
        builder.port(serverPort!!)
    }

    if (username!!.isNotBlank()) {
        builder.username(username!!)
    }
    if (password!!.isNotBlank()) {
        builder.password(password!!)
    }
    if (sni!!.isNotBlank()) {
        builder.addQueryParameter("sni", sni)
    }
    if (name!!.isNotBlank()) {
        builder.encodedFragment(name!!.urlSafe())
    }

    return builder.toString()
}
