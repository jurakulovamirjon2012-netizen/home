package com.amirjon.callcore

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

/**
 * Single entry point to Firebase. The app is built without google-services.json when the CI secret
 * is missing; then [isConfigured] is false and every call screen explains it instead of crashing.
 *
 * Anonymous sign-in gives every install a stable uid so the database rules can say
 * "only the owner of number 739104 may change /ids/739104".
 */
object FirebaseGate {
    private const val TAG = "FirebaseGate"
    private val mutex = Mutex()
    @Volatile private var db: FirebaseDatabase? = null

    fun isConfigured(ctx: Context): Boolean = try {
        FirebaseApp.getApps(ctx.applicationContext).isNotEmpty() || FirebaseApp.initializeApp(ctx.applicationContext) != null
    } catch (e: Exception) {
        false
    }

    /** Root of the Realtime Database, or null when Firebase is not set up. */
    fun root(ctx: Context): DatabaseReference? {
        if (!isConfigured(ctx)) return null
        val d = db ?: synchronized(this) {
            db ?: try {
                val url = CallSettings(ctx).databaseUrl
                val inst = if (url.isNotBlank()) FirebaseDatabase.getInstance(url) else FirebaseDatabase.getInstance()
                try { inst.setPersistenceEnabled(false) } catch (_: Exception) {}
                inst.also { db = it }
            } catch (e: Exception) {
                Log.w(TAG, "Realtime Database unavailable: ${e.message}")
                null
            }
        } ?: return null
        return d.reference
    }

    /** The anonymous uid of this install (signs in on first use). Null when offline or not configured. */
    suspend fun uid(ctx: Context): String? = mutex.withLock {
        if (!isConfigured(ctx)) return null
        val auth = FirebaseAuth.getInstance()
        auth.currentUser?.uid?.let { return it }
        return try {
            withTimeout(15_000) { auth.signInAnonymously().await() }.user?.uid
        } catch (e: Exception) {
            Log.w(TAG, "anonymous sign-in failed (enable Anonymous in Firebase Authentication): ${e.message}")
            null
        }
    }

    /** A server timestamp placeholder for writes. */
    val serverTime: Any get() = com.google.firebase.database.ServerValue.TIMESTAMP
}
