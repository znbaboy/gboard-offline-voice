package app.template.patches.gboard.voice

import app.morphe.patcher.patch.PatchException

internal const val FORMATTER_FILES = "dl.google.com/gboard/klp/experiment/smartdictation/en/"

/** Gboard's punctuation / emoji files (Google's, about 5 MB) and their SHA-256. */
internal val FORMATTER_FILE_HASHES = mapOf(
    "punctuation_model.tflite" to
        "75640022c793e9ab92968f59a108318d4dafa8ea95b7ec62d68f516c9ce733cf",
    "capitalization_model.tflite" to
        "30a93b4d656802a21035daa33be1d632cc1086b23299f618f249da554896f775",
    "capitalization_vocab.txt" to
        "38a125c90d28566a13facca5dcf750e9950279ccffb19ed7e656452f9bd441ea",
    "spoken_punctuation_model.tflite" to
        "4bada1e85d43072389a6042852f7a533d9b3c3ca408fe968f2f8c7af6322034e",
    "spoken_punctuation_config.binarypb" to
        "5a22bb42af06aa4dc180c1dbee56cf5e7031d82c48b4ee22a4934415c8fd5afc",
    "spoken_emojis_patterns.binarypb" to
        "b9269968d5febade3ec73a91afae3761bb222df12ebf67cde04127cc0ec07d20",
    "corrections_query_alternatives.binarypb" to
        "d2e5e5e5be8fa16e969327adfce7827816f101072e256573dea7b6ed18de961c",
)

/** How English words sound (Google's, 175 KB), for learning from corrections. */
internal const val PRONUNCIATION_FILE = "dl.google.com/android/voice/gboard/g2p_resources/en-US/g2p_resources.zip"
internal const val PRONUNCIATION_FILE_HASH = "c734f67772f5bbccc11f92d519c2a0862ca1547ea572e58c90781bd1d718bbdd"

/**
 * Fetches one of those files from Google. On phones, patching runs in a bare process that may not find
 * the system's trusted certificates, so HTTPS is tried as is, then with the certificates read from the
 * system folders. The last resort is plain HTTP, where the file must match its known SHA-256.
 */
internal fun downloadGoogleFile(address: String, sha256: String, out: java.io.File) {
    val name = address.substringAfterLast('/')
    val errors = mutableListOf<String>()
    fun attempt(label: String, url: String, checkHash: Boolean, ssl: () -> javax.net.ssl.SSLSocketFactory?): Boolean =
        try {
            val conn = java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection
            ssl()?.let { (conn as javax.net.ssl.HttpsURLConnection).sslSocketFactory = it }
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            val bytes = try {
                if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
            if (bytes.isEmpty()) throw java.io.IOException("empty file")
            if (checkHash) {
                val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                if (hash != sha256) throw java.io.IOException("unexpected file content")
            }
            out.writeBytes(bytes)
            true
        } catch (e: Exception) {
            errors += "$label: $e"
            false
        }
    repeat(2) {
        if (attempt("https", "https://$address", false) { null }) return
        if (attempt("https, system certificates", "https://$address", false) { systemCertificates }) return
        if (attempt("http, checked", "http://$address", true) { null }) return
    }
    throw PatchException(
        "Couldn't download $name from Google. Patching needs internet: check the connection and patch again.\n" +
            errors.distinct().joinToString("\n"),
    )
}

/** TLS that trusts the certificates in the system's own folders (Android 14+, older Android, Linux). */
private val systemCertificates: javax.net.ssl.SSLSocketFactory by lazy {
    val store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply { load(null, null) }
    val factory = java.security.cert.CertificateFactory.getInstance("X.509")
    val folder = listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts", "/etc/ssl/certs")
        .map { java.io.File(it) }.firstOrNull { !it.listFiles().isNullOrEmpty() }
        ?: throw java.io.IOException("no system certificates found")
    var n = 0
    folder.listFiles()!!.filter { it.isFile }.forEach { f ->
        try {
            f.inputStream().buffered().use { store.setCertificateEntry("ca${n++}", factory.generateCertificate(it)) }
        } catch (_: Exception) {
            // Not a certificate: skip it.
        }
    }
    val trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
    trust.init(store)
    javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }.socketFactory
}

