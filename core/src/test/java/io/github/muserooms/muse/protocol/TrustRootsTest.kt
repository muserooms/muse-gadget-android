package io.github.muserooms.muse.protocol

import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TrustRootsTest {
    // Official linux/tests/vectors/distrusted_roots.pem: two compromised roots, then two retired ones.
    private val roots: List<X509Certificate> = javaClass.classLoader!!
        .getResourceAsStream("vectors/distrusted_roots.pem")!!
        .use { CertificateFactory.getInstance("X.509").generateCertificates(it).map { c -> c as X509Certificate } }

    @Test fun compromisedRootsAreRefused() {
        assertEquals(4, roots.size)
        roots.take(2).forEach { root -> assertThrows(CertificateException::class.java) { checkMuseChain(listOf(root)) } }
    }

    @Test fun retiredRootsOnlyWarn() {
        assertEquals(setOf("emSign Root CA - C1"), checkMuseChain(listOf(roots[2])))
        assertEquals(setOf("emSign ECC Root CA - C3"), checkMuseChain(listOf(roots[3])))
    }
}
