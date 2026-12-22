package app.callfolio.phone

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import app.callfolio.BuildConfig
import app.callfolio.app
import app.callfolio.core.ApiError
import app.callfolio.core.Call
import app.callfolio.core.DriveApi
import app.callfolio.core.Http
import app.callfolio.core.SavedNote
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.FormBody
import okhttp3.Request
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Signing in to Google Drive, through Google's own dialog. Google hands out a fresh token each time, so nothing about
 * the account is stored here. The notes are written by [DriveApi].
 */
class GoogleDrive(private val context: Context) {
    /** Google knows an app by its package and signature. A build that is not registered has no Drive option. */
    val isAvailable: Boolean get() = BuildConfig.GOOGLE_DRIVE

    private suspend fun ask(): AuthorizationResult = try {
        Identity.getAuthorizationClient(context)
            .authorize(AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(DriveApi.SCOPE))).build()).await()
    } catch (e: ApiException) {
        throw ApiError.Failed("Google did not answer (${e.statusCode}). This build may not be registered with Google: see docs/GOOGLE_DRIVE.md.")
    }

    /** Null when connected; otherwise Google's page to show, whose answer goes to [connected]. */
    suspend fun connect(): PendingIntent? {
        val result = ask()
        if (result.hasResolution()) return result.pendingIntent
        accept(result)
        return null
    }

    fun connected(answer: Intent?) {
        val result = try {
            Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(answer)
        } catch (_: ApiException) {
            throw ApiError.Failed("Google Drive was not connected.")
        }
        accept(result)
    }

    private fun accept(result: AuthorizationResult) {
        // Google lets people untick a permission on the consent page.
        if (result.accessToken == null || DriveApi.SCOPE !in result.grantedScopes) {
            throw ApiError.Failed("Google Drive access was not allowed. Connect again and tick the Drive permission.")
        }
        app.settings.update { it.copy(driveConnected = true) }
    }

    suspend fun disconnect() {
        runCatching {
            val token = ask().accessToken ?: return@runCatching
            Http.send(Request.Builder().url("https://oauth2.googleapis.com/revoke").post(FormBody.Builder().add("token", token).build()).build(), "Google")
        }
        app.settings.update { it.copy(driveConnected = false, driveFolderId = null) }
    }

    suspend fun save(markdown: String, folder: String, name: String, call: Call): SavedNote {
        val s = app.settings.value
        val token = ask().accessToken?.takeIf { s.driveConnected } ?: run {
            app.settings.update { it.copy(driveConnected = false) }
            throw ApiError.MissingKey("Connect Google Drive in Settings, then tap Retry.")
        }
        val saved = DriveApi(token).save(markdown, name, folder, s.driveAsDoc, call.driveFileId, s.driveFolderId) { id -> app.settings.update { it.copy(driveFolderId = id) } }
        return SavedNote("Callfolio/$folder/$name", driveId = saved.id, driveLink = saved.link)
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
        addOnSuccessListener { c.resume(it) }
        addOnFailureListener { c.resumeWithException(it) }
        addOnCanceledListener { c.cancel() }
    }
}
