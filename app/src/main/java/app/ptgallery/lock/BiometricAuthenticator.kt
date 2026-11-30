package app.ptgallery.lock

import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.ptgallery.data.security.KeyStores
import java.lang.ref.WeakReference
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

enum class AuthAvailability { AVAILABLE, NOTHING_ENROLLED, UNSUPPORTED }

enum class AuthResult { SUCCESS, CANCELLED, UNAVAILABLE, KEY_INVALIDATED, FAILED }

data class AuthRequest(
    val title: String,
    val subtitle: String,
    val allowDeviceCredential: Boolean,
    /**
     * Require the prompt to unlock an authentication-bound Keystore key, so success is proven
     * by the keystore rather than by a callback alone.
     */
    val requireKeystoreProof: Boolean = false,
)

/** Biometrics gate access to the session; they never act as, or replace, the encryption key. */
interface BiometricAuthenticator {
    fun availability(allowDeviceCredential: Boolean): AuthAvailability

    suspend fun authenticate(request: AuthRequest): AuthResult

    /** Discards the authentication-bound key, e.g. after the user re-confirms following invalidation. */
    fun resetProofKey()
}

/** The foreground activity, needed to host the system prompt. */
class ActivityHolder {
    private var reference = WeakReference<FragmentActivity>(null)

    var activity: FragmentActivity?
        get() = reference.get()
        set(value) {
            reference = WeakReference(value)
        }
}

class SystemBiometricAuthenticator(
    private val context: android.content.Context,
    private val activities: ActivityHolder,
) : BiometricAuthenticator {

    override fun availability(allowDeviceCredential: Boolean): AuthAvailability =
        when (BiometricManager.from(context).canAuthenticate(authenticators(allowDeviceCredential, false))) {
            BiometricManager.BIOMETRIC_SUCCESS -> AuthAvailability.AVAILABLE
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> AuthAvailability.NOTHING_ENROLLED
            else -> AuthAvailability.UNSUPPORTED
        }

    override suspend fun authenticate(request: AuthRequest): AuthResult = withContext(Dispatchers.Main.immediate) {
        val activity = activities.activity ?: return@withContext AuthResult.UNAVAILABLE
        if (availability(request.allowDeviceCredential) != AuthAvailability.AVAILABLE) {
            return@withContext AuthResult.UNAVAILABLE
        }
        // CryptoObject together with device-credential fallback is only supported from Android 11.
        // Before that, a keystore proof means requiring a strong biometric.
        var proof: Cipher? = null
        var allowCredential = request.allowDeviceCredential
        if (request.requireKeystoreProof) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) allowCredential = false
            proof = try {
                proofCipher(allowCredential)
            } catch (_: KeyPermanentlyInvalidatedException) {
                return@withContext AuthResult.KEY_INVALIDATED
            } catch (_: GeneralSecurityException) {
                return@withContext AuthResult.UNAVAILABLE
            } catch (_: IllegalStateException) {
                return@withContext AuthResult.UNAVAILABLE
            }
        }
        val allowed = authenticators(allowCredential, request.requireKeystoreProof)

        suspendCancellableCoroutine { continuation ->
            val prompt = BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(context),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (!continuation.isActive) return
                        if (!request.requireKeystoreProof) {
                            continuation.resume(AuthResult.SUCCESS)
                            return
                        }
                        // This only works if the keystore really observed a successful authentication.
                        val proven = runCatching { result.cryptoObject!!.cipher!!.doFinal(PROOF_INPUT) }.isSuccess
                        continuation.resume(if (proven) AuthResult.SUCCESS else AuthResult.FAILED)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (!continuation.isActive) return
                        val result = when (errorCode) {
                            BiometricPrompt.ERROR_USER_CANCELED,
                            BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                            BiometricPrompt.ERROR_CANCELED,
                            -> AuthResult.CANCELLED

                            else -> AuthResult.FAILED
                        }
                        continuation.resume(result)
                    }
                },
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(request.title)
                .setSubtitle(request.subtitle)
                .setAllowedAuthenticators(allowed)
                .apply { if (allowed and DEVICE_CREDENTIAL == 0) setNegativeButtonText("Cancel") }
                .build()
            val crypto = proof?.let { BiometricPrompt.CryptoObject(it) }
            if (crypto != null) prompt.authenticate(info, crypto) else prompt.authenticate(info)
            continuation.invokeOnCancellation { prompt.cancelAuthentication() }
        }
    }

    override fun resetProofKey() {
        KeyStores.android().deleteEntry(PROOF_ALIAS)
    }

    private fun authenticators(allowDeviceCredential: Boolean, strongOnly: Boolean): Int {
        val biometric = if (strongOnly) BIOMETRIC_STRONG else BIOMETRIC_WEAK
        if (!allowDeviceCredential) return biometric
        // BIOMETRIC_STRONG | DEVICE_CREDENTIAL is not supported on Android 9 and 10.
        val strongWithCredentialUnsupported =
            Build.VERSION.SDK_INT == Build.VERSION_CODES.P || Build.VERSION.SDK_INT == Build.VERSION_CODES.Q
        val base = if (strongWithCredentialUnsupported) BIOMETRIC_WEAK else biometric
        return base or DEVICE_CREDENTIAL
    }

    private fun proofCipher(allowDeviceCredential: Boolean): Cipher {
        val alias = PROOF_ALIAS
        val existing = KeyStores.android().getKey(alias, null) as? SecretKey
        val key = existing ?: KeyStores.generate(alias) {
            setUserAuthenticationRequired(true)
            setInvalidatedByBiometricEnrollment(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) requireAuthenticationPerUse(this, allowDeviceCredential)
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun requireAuthenticationPerUse(
        builder: android.security.keystore.KeyGenParameterSpec.Builder,
        allowDeviceCredential: Boolean,
    ) {
        var types = KeyProperties.AUTH_BIOMETRIC_STRONG
        if (allowDeviceCredential) types = types or KeyProperties.AUTH_DEVICE_CREDENTIAL
        builder.setUserAuthenticationParameters(0, types)
    }

    private companion object {
        const val PROOF_ALIAS = "ptg_auth_proof_v1"
        val PROOF_INPUT = "ptg-auth-proof".toByteArray()
    }
}
