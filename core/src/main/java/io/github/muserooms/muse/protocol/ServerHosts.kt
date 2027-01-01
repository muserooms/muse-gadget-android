package io.github.muserooms.muse.protocol

object ServerHosts {
    val ALLOWED_API_URLS = setOf("https://api.muse.ai", "https://hatch-api.meta.ai")
    const val DEFAULT_API_BASE = "https://api.muse.ai"
    const val DEFAULT_NOISE_HOST = "hatch.metaaivm.com"
    val ALLOWED_NOISE_HOSTS = setOf(DEFAULT_NOISE_HOST)

    fun apiAllowed(url: String?): Boolean = url.isNullOrEmpty() || url in ALLOWED_API_URLS
    fun noiseAllowed(host: String?): Boolean = host.isNullOrEmpty() || host in ALLOWED_NOISE_HOSTS

    fun apiRoot(apiUrlV2: String?): String =
        (if (apiAllowed(apiUrlV2) && !apiUrlV2.isNullOrEmpty()) apiUrlV2 else DEFAULT_API_BASE).trimEnd('/')

    fun noiseHost(saved: String?): String =
        if (noiseAllowed(saved) && !saved.isNullOrEmpty()) saved else DEFAULT_NOISE_HOST
}
