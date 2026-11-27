package com.karga.android.pairing

/**
 * A parsed `karga-pair://` QR offer (docs/contracts/karga-pairing.md §3).
 * Parsing is strict: any deviation from v1 is refused, never guessed.
 */
data class PairingOffer(
    val host: String,
    val port: Int,
    val deviceName: String,
    /** 43-character unpadded base64url, exactly as scanned. */
    val nonce: String,
)

/** Why a QR payload was refused. Content-free: no part of the URI is echoed. */
enum class PairingUriProblem {
    NotKargaScheme,
    UnsupportedVersion,
    Malformed,
    BadHost,
    BadPort,
    BadName,
    BadNonce,
}

object KargaPairingUri {

    const val SCHEME = "karga-pair://"
    private const val NONCE_CHARS = 43
    private const val MAX_NAME = 64
    private val NAME_CHARS = ('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('.', '_', '-')
    private val NONCE_ALPHABET = ('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('-', '_')
    private val HOST_CHARS = ('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('.', '-')

    /** Parses a scanned payload; a [Result] failure carries only the category. */
    fun parse(uri: String): Result<PairingOffer> {
        val trimmed = uri.trim()
        if (!trimmed.startsWith(SCHEME)) return Result.failure(PairingUriFailure(PairingUriProblem.NotKargaScheme))
        val body = trimmed.removePrefix(SCHEME)
        val query = body.substringAfter('?', missingDelimiterValue = "")
        val path = body.substringBefore('?')
        if (body.count { it == '?' } > 1) return fail(PairingUriProblem.Malformed)
        if (query.isEmpty()) return fail(PairingUriProblem.UnsupportedVersion) // ?v=1 is required
        if (query != "v=1") return fail(PairingUriProblem.UnsupportedVersion)

        val slash = path.indexOf('/')
        if (slash <= 0) return fail(PairingUriProblem.Malformed)
        val authority = path.substring(0, slash)
        val rest = path.substring(slash + 1)
        val nameEnd = rest.indexOf('/')
        if (nameEnd <= 0) return fail(PairingUriProblem.Malformed)
        val name = rest.substring(0, nameEnd)
        val nonce = rest.substring(nameEnd + 1)

        val (host, port) = parseAuthority(authority).getOrElse { return Result.failure(it) }
        if (name.isEmpty() || name.length > MAX_NAME || name.any { it !in NAME_CHARS }) {
            return fail(PairingUriProblem.BadName)
        }
        if (nonce.length != NONCE_CHARS || nonce.any { it !in NONCE_ALPHABET }) {
            return fail(PairingUriProblem.BadNonce)
        }
        return Result.success(PairingOffer(host = host, port = port, deviceName = name, nonce = nonce))
    }

    private fun parseAuthority(authority: String): Result<Pair<String, Int>> {
        if (authority.contains('@') || authority.contains('[') || authority.contains(']')) {
            return fail(PairingUriProblem.BadHost) // no userinfo, no IPv6 literals in v1
        }
        val colon = authority.lastIndexOf(':')
        if (colon <= 0) return fail(PairingUriProblem.BadHost)
        val host = authority.substring(0, colon)
        val portText = authority.substring(colon + 1)
        if (host.isEmpty() || host.any { it !in HOST_CHARS } || host.startsWith('.') || host.startsWith('-')) {
            return fail(PairingUriProblem.BadHost)
        }
        val port = portText.takeIf { it.isNotEmpty() && it.all(Char::isDigit) && it.length <= 5 }?.toInt()
        if (port == null || port !in 1..65_535) return fail(PairingUriProblem.BadPort)
        return Result.success(host to port)
    }

    private fun fail(problem: PairingUriProblem): Result<Nothing> =
        Result.failure(PairingUriFailure(problem))
}

class PairingUriFailure(val problem: PairingUriProblem) : IllegalArgumentException(problem.name)
