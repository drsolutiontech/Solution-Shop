package com.solutionshop.app

import android.webkit.WebView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import org.json.JSONObject

/** Signs in with a Google account on the phone, then hands the token to the website. */
class GoogleLogin(private val activity: AppCompatActivity, private val webView: WebView) {

    /** Step 1: the page asks the website for a one-time value. */
    fun start() {
        webView.evaluateJavascript(
            "fetch('/auth/google/app',{headers:{'Accept':'application/json'},credentials:'same-origin'})" +
                ".then(function(r){return r.json()})" +
                ".then(function(d){SolutionShop.googleSignIn(d.nonce,d.token)})" +
                ".catch(function(){SolutionShop.googleFailed()})",
            null
        )
    }

    /** Step 2: show the phone's Google account picker. */
    fun pickAccount(nonce: String, csrf: String) {
        val option = GetSignInWithGoogleOption
            .Builder(activity.getString(R.string.google_web_client_id))
            .setNonce(nonce)
            .build()

        CredentialManager.create(activity).getCredentialAsync(
            activity,
            GetCredentialRequest.Builder().addCredentialOption(option).build(),
            null,
            ContextCompat.getMainExecutor(activity),
            object : CredentialManagerCallback<GetCredentialResponse, GetCredentialException> {
                override fun onResult(result: GetCredentialResponse) {
                    val credential = result.credential
                    if (credential is CustomCredential &&
                        credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                    ) {
                        submit(GoogleIdTokenCredential.createFrom(credential.data).idToken, csrf)
                    } else {
                        failed()
                    }
                }

                override fun onError(e: GetCredentialException) {
                    if (e !is GetCredentialCancellationException) failed()
                }
            }
        )
    }

    /** Step 3: post the token to Laravel so the app's own session is logged in. */
    private fun submit(idToken: String, csrf: String) {
        webView.evaluateJavascript(
            "(function(){var f=document.createElement('form');f.method='POST';f.action='/auth/google/app';" +
                "var v={_token:${JSONObject.quote(csrf)},credential:${JSONObject.quote(idToken)}};" +
                "for(var k in v){var i=document.createElement('input');i.type='hidden';i.name=k;i.value=v[k];f.appendChild(i)}" +
                "document.body.appendChild(f);f.submit()})()",
            null
        )
    }

    fun failed() {
        Toast.makeText(activity, "Google sign-in failed. Please try again.", Toast.LENGTH_LONG).show()
    }
}
