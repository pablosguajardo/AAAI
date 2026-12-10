package com.aaai.app.utils

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import com.aaai.app.BuildConfig

/**
 * Android Auto only shows the renamed + internally signed copy of AAAI (<original>.aaai), not the
 * GitHub release installed as-is. This helper tells which copy is running and remembers the
 * user's choice.
 *
 * Flow A (accepted): the original is replaced by the renamed copy; later updates are renamed and
 * signed again before installing (same package + same internal key, so Android accepts them).
 * Flow B (declined): nothing changes; updates are downloaded and installed as-is.
 *
 * Signing key continuity: the internal key is derived from ANDROID_ID, but since Android 8 ANDROID_ID
 * depends on the signature of the app that asks for it. The copy (other signature) would therefore
 * derive a DIFFERENT key and its updates would fail with -7. To avoid it, the original stamps its
 * signing seed into the copy's manifest ([META_SIGNING_SEED]) and the copy keeps using it.
 */
object AaMigration {

    private const val TAG = "com.aaai.app-AaMigration"
    private const val PREFS = "aa_migration"
    private const val KEY_CHOICE = "choice"
    const val CHOICE_ACCEPTED = "accepted"
    const val CHOICE_DECLINED = "declined"

    /** Manifest meta-data (in the copy) holding the signing seed, hex encoded. */
    const val META_SIGNING_SEED = "com.aaai.signing_seed"

    /** Manifest meta-data (in the copy) holding the original's signing keystore (PKCS12), base64. */
    const val META_SIGNING_KEYSTORE = "com.aaai.signing_keystore"

    /** Package of the GitHub release (BuildConfig is compiled once, so it is never the renamed one). */
    val originalPackage: String get() = BuildConfig.APPLICATION_ID

    /** Package of the copy that Android Auto shows. */
    val aaPackage: String get() = PackageNaming.fixedName(originalPackage)

    /** True when this process is the renamed copy (<original>.aaai). */
    fun isAaCopy(context: Context): Boolean = context.packageName != originalPackage

    /** True when the renamed copy is installed on the device. */
    fun isAaCopyInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(aaPackage, 0); true
    } catch (e: Exception) { false }

    fun choice(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CHOICE, null)

    fun setChoice(context: Context, value: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CHOICE, value).apply()
    }

    /** Ask only the original install, only once, and only if the copy does not exist yet. */
    fun shouldOffer(context: Context): Boolean =
        !isAaCopy(context) && choice(context) == null && !isAaCopyInstalled(context)

    // -------------------------------------------------------------------------
    // Signing seed
    // -------------------------------------------------------------------------

    /**
     * Seed the internal signing key is derived from. The copy uses the one stamped in its own manifest
     * (inherited from the original); otherwise it comes from this device's ANDROID_ID.
     */
    fun signingSeed(context: Context): ByteArray {
        if (isAaCopy(context)) embeddedSeed(context)?.let {
            Log.d(TAG, "signingSeed: source=EMBEDDED pkg=${context.packageName} seedFp=${seedFp(it)}")
            return it
        }
        @Suppress("HardwareIds")
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        val seed = DeterministicKey.seedFor(androidId)
        // ANDROID_ID itself is never logged: only its length and a short hash (to compare across installs).
        Log.d(
            TAG,
            "signingSeed: source=ANDROID_ID pkg=${context.packageName} isCopy=${isAaCopy(context)} " +
                "androidIdLen=${androidId?.length ?: -1} androidIdFp=${androidId?.let { seedFp(it.toByteArray()) }} " +
                "seedFp=${seedFp(seed)} ownSig=${SigningCheck.ownAppSigningFingerprints(context)}"
        )
        return seed
    }

    /** First 4 bytes of SHA-256, for logs only. */
    private fun seedFp(bytes: ByteArray): String = try {
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).take(4).joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { "?" }

    /** [signingSeed] as hex, to stamp into the manifest of the copy being built. */
    fun signingSeedHex(context: Context): String = toHex(signingSeed(context))

    private fun embeddedSeed(context: Context): ByteArray? = try {
        context.packageManager
            .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
            .metaData?.getString(META_SIGNING_SEED)
            ?.takeIf { it.length == 64 }
            ?.let { fromHex(it) }
    } catch (e: Exception) { null }

    /** Keystore of this (original) install as base64, to stamp into the copy so it signs with the SAME key. */
    fun signingKeystoreB64(context: Context): String? = try {
        ApkSigner.getOrCreateKeystore(context)?.readBytes()
            ?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
    } catch (e: Exception) { null }

    /** Keystore bytes inherited from the original (only meaningful in the copy), or null. */
    fun embeddedKeystore(context: Context): ByteArray? {
        if (!isAaCopy(context)) return null
        return try {
            context.packageManager
                .getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                .metaData?.getString(META_SIGNING_KEYSTORE)
                ?.takeIf { it.isNotBlank() }
                ?.let { android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }
        } catch (e: Exception) { null }
    }

    private fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun fromHex(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
