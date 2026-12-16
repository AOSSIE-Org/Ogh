package org.aossie.ogh.oauth

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Revokes a Google OAuth grant without exposing the token in URLs or logs. */
class GoogleTokenRevoker(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val revocationUrl: String = GOOGLE_REVOCATION_URL,
) {
    /** Succeeds when Google revokes the grant, or reports that the token is already dead. */
    fun revoke(token: String) {
        require(token.isNotBlank()) { "Cannot revoke a blank token" }

        val request = Request.Builder()
            .url(revocationUrl)
            .post(FormBody.Builder().add("token", token).build())
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful && !isAlreadyInvalid(response.code, response.body.string())) {
                throw GoogleRevocationException(response.code)
            }
        }
    }

    // An expired or already revoked token has nothing left to revoke. Treating it as a
    // failure would leave the account impossible to disconnect.
    private fun isAlreadyInvalid(code: Int, body: String): Boolean =
        code == 400 && runCatching { JSONObject(body).optString("error") }.getOrNull() == "invalid_token"

    private companion object {
        const val GOOGLE_REVOCATION_URL = "https://oauth2.googleapis.com/revoke"
    }
}

class GoogleRevocationException(val statusCode: Int) :
    Exception("Google authorization could not be revoked (HTTP $statusCode)")
