package io.github.muserooms.muse.protocol

import android.net.http.X509TrustManagerExtensions
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// (certificate SHA-256, SubjectPublicKeyInfo SHA-256), as in the official tls.py. The key hash
// also catches a reissue of the same root.
//
// Compromised: emSign ECC Root CA - G3 and Comodo AAA Services root. A chain through either is refused.
private val compromised = setOf(
    "86a1ecba089c4a8d3bbe2734c612ba341d813e043cf9e8a862cd5c57a36bbe6b",
    "8d417db2dd8bf5e3084d1e3f196d583849d81bdd4c00c70b9d39369e96b8c782",
    "d7a7a0fb5d7e2731d771e9484ebcdef71d5f0c3e0a2948782bc83ee0ea699ef4",
    "bd153ed7b0434f6886b17bce8bbe84ed340c7132d702a8f4fa318f756ecbd6f3",
)

// Retired at eMudhra's request, not compromised: emSign Root CA - C1 and emSign ECC Root CA - C3.
// The official client only warns while the trust store still holds them, and so does this one.
private val retired = mapOf(
    "125609aa301da0a249b97a8239cb6a34216f44dcac9f3954b14292f2e8c8608f" to "emSign Root CA - C1",
    "b7408b4d2be0238ba37004dd34e276c6019bd2f24c9db7d4980f5f6c359a4bcc" to "emSign Root CA - C1",
    "bc4d809b15189d78db3e1d8cf4f9726a795da1643ca5f1358e1ddb0edc0d7eb3" to "emSign ECC Root CA - C3",
    "eabc185c4e82d942b1a5978ba3c0181487d6b3b9974e5c49f72f6d0bd9637150" to "emSign ECC Root CA - C3",
)

private val warnedRetired = java.util.Collections.synchronizedSet(mutableSetOf<String>())
private val trustLog = java.util.logging.Logger.getLogger("MuseTrust")

/** Refuses a chain through a compromised root; returns the names of retired roots it passes through. */
internal fun checkMuseChain(chain: List<X509Certificate>): Set<String> {
    val digest = MessageDigest.getInstance("SHA-256")
    val seen = linkedSetOf<String>()
    for (cert in chain) {
        for (data in listOf(cert.encoded, cert.publicKey.encoded)) {
            val hash = digest.digest(data).joinToString("") { "%02x".format(it) }
            if (hash in compromised) throw CertificateException("Distrusted Muse CA")
            retired[hash]?.let(seen::add)
        }
    }
    for (name in seen) {
        if (warnedRetired.add(name)) trustLog.warning("Muse chain uses the retired root $name; the system still trusts it")
    }
    return seen
}

internal class MuseTrustManager(
    private val system: X509TrustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().single(),
) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        system.checkClientTrusted(chain, authType)

    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

    private val platform = X509TrustManagerExtensions(system)

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        checkServerTrusted(chain, authType, null)
    }

    // Android also invokes this overload by reflection. Inspect the built path including the local anchor.
    fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, host: String?): List<X509Certificate> =
        platform.checkServerTrusted(chain, authType, host).also { checkMuseChain(it) }
}
