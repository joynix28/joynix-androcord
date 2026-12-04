// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.adb

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.conscrypt.Conscrypt
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * Client ADB intégré. Après appairage au débogage sans fil, il parle à adbd
 * sur le même téléphone et ouvre des flux shell en UID 2000, sans root.
 */
class AdbManager private constructor(context: Context) : AbsAdbConnectionManager() {
    private val appContext = context.applicationContext
    private val identityDir = File(appContext.filesDir, "adb").apply { mkdirs() }
    private val keyFile = File(identityDir, "adb_key.pkcs8")
    private val certFile = File(identityDir, "adb_cert.der")

    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        ensureConscrypt()
        setApi(Build.VERSION.SDK_INT)
        setTimeout(20, TimeUnit.SECONDS)
        if (!keyFile.exists() || !certFile.exists()) generateIdentity()
        privateKey = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
        certificate = certFile.inputStream().use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = "androcord"

    fun pairLocal(host: String, port: Int, code: String): Result<Boolean> = runCatching {
        ensureConscrypt()
        pair(host, port, code)
    }

    fun connectLocal(host: String, port: Int): Result<Boolean> = runCatching {
        ensureConscrypt()
        connect(host, port)
    }

    fun shell(command: String): Result<String> = runCatching {
        val stream: AdbStream = openStream("shell:$command")
        try {
            stream.openInputStream().bufferedReader().use { it.readText() }
        } finally {
            runCatching { stream.close() }
        }
    }

    private fun generateIdentity() {
        val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048)
        }.generateKeyPair()
        val cert = selfSignedCertificate(keyPair)
        keyFile.writeBytes(keyPair.private.encoded)
        certFile.writeBytes(cert.encoded)
    }

    private fun selfSignedCertificate(keyPair: KeyPair): X509Certificate {
        val provider = BouncyCastleProvider()
        val name = X500Name("CN=androcord, OU=adb, O=Joy")
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.valueOf(now),
            Date(now - 24L * 60L * 60L * 1000L),
            Date(now + 20L * 365L * 24L * 60L * 60L * 1000L),
            name,
            keyPair.public,
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(provider)
            .build(keyPair.private)
        return JcaX509CertificateConverter()
            .setProvider(provider)
            .getCertificate(builder.build(signer))
    }

    companion object {
        @Volatile private var instance: AdbManager? = null

        fun getInstance(context: Context): AdbManager =
            instance ?: synchronized(this) {
                instance ?: AdbManager(context.applicationContext).also { instance = it }
            }

        private fun ensureConscrypt() {
            runCatching {
                val provider = Conscrypt.newProvider()
                if (Security.getProvider(provider.name) == null) {
                    Security.insertProviderAt(provider, 1)
                }
            }
        }
    }
}
