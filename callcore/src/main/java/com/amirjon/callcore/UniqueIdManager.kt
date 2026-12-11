package com.amirjon.callcore

import android.content.Context
import android.util.Log
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.MutableData
import com.google.firebase.database.Transaction
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import kotlin.coroutines.resume

/**
 * Gives this install its own call number, once.
 *
 * On first launch a random 7-digit number (configurable 6..8) is drawn and *reserved atomically* in
 * Firebase with a transaction on /ids/{number}: the write only commits when the node is empty, so two
 * phones can never end up with the same number even if they draw it at the same moment. The number
 * is then saved in SharedPreferences and never changes (until the app data is cleared).
 *
 * Re-running [ensureId] is safe: an already-saved number is re-checked so that a database reset
 * re-creates the reservation with the same number.
 */
class UniqueIdManager(ctx: Context, private val role: AppRole, private val length: Int = DEFAULT_LENGTH) {

    private val app = ctx.applicationContext
    private val sp = app.getSharedPreferences("callcore_identity", Context.MODE_PRIVATE)

    sealed class Result {
        data class Ready(val id: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    /** The saved number, or null before the first successful reservation. */
    val currentId: String? get() = sp.getString(KEY_ID, null)?.takeIf { IdFormat.isValid(it) }

    /** Returns the saved number or creates and reserves a new one. Needs internet the first time. */
    suspend fun ensureId(): Result {
        val root = FirebaseGate.root(app) ?: return currentId?.let { Result.Ready(it) }
            ?: Result.Failed("Firebase is not configured in this build.")
        val uid = FirebaseGate.uid(app) ?: return currentId?.let { Result.Ready(it) }
            ?: Result.Failed("No internet, or Anonymous sign-in is disabled in Firebase.")

        currentId?.let { saved ->
            // Already have one: make sure the reservation still exists and is ours.
            return when (reserve(root.child("ids").child(saved), uid)) {
                Reserve.OK -> Result.Ready(saved)
                Reserve.TAKEN -> {
                    // Only possible if the database was edited by hand. Draw a fresh number.
                    Log.w(TAG, "saved number $saved belongs to someone else now; drawing a new one")
                    sp.edit().remove(KEY_ID).apply()
                    drawAndReserve(root, uid)
                }
                Reserve.ERROR -> Result.Ready(saved)   // offline: keep using the saved number
            }
        }
        return drawAndReserve(root, uid)
    }

    private suspend fun drawAndReserve(root: com.google.firebase.database.DatabaseReference, uid: String): Result {
        val rnd = SecureRandom()
        repeat(MAX_ATTEMPTS) {
            val candidate = IdFormat.generate(rnd, length)
            when (reserve(root.child("ids").child(candidate), uid)) {
                Reserve.OK -> {
                    sp.edit().putString(KEY_ID, candidate).apply()
                    return Result.Ready(candidate)
                }
                Reserve.TAKEN -> Log.i(TAG, "collision on $candidate, drawing again")
                Reserve.ERROR -> return Result.Failed("Could not reach Firebase. Check the internet and the database rules.")
            }
        }
        return Result.Failed("Could not find a free number. Try again.")
    }

    private enum class Reserve { OK, TAKEN, ERROR }

    /** Atomic "create if empty (or already mine)". */
    private suspend fun reserve(ref: com.google.firebase.database.DatabaseReference, uid: String): Reserve = try {
        withTimeout(20_000) {
            // Cheap pre-check: a number owned by someone else is TAKEN (the rules would also deny the write).
            val existing = ref.get().await()
            val owner = existing.child("uid").getValue(String::class.java)
            if (existing.exists() && owner != uid) return@withTimeout Reserve.TAKEN
            suspendCancellableCoroutine { cont ->
                ref.runTransaction(object : Transaction.Handler {
                    override fun doTransaction(current: MutableData): Transaction.Result {
                        val owner = current.child("uid").getValue(String::class.java)
                        if (current.value != null && owner != uid) return Transaction.abort()
                        current.value = mapOf(
                            "uid" to uid,
                            "role" to role.name.lowercase(),
                            "createdAt" to (current.child("createdAt").value ?: System.currentTimeMillis())
                        )
                        return Transaction.success(current)
                    }

                    override fun onComplete(error: DatabaseError?, committed: Boolean, snapshot: DataSnapshot?) {
                        if (!cont.isActive) return
                        cont.resume(
                            when {
                                error?.code == DatabaseError.PERMISSION_DENIED -> Reserve.TAKEN   // someone else owns it
                                error != null -> { Log.w(TAG, "reserve failed: ${error.message}"); Reserve.ERROR }
                                committed -> Reserve.OK
                                else -> Reserve.TAKEN
                            }
                        )
                    }
                }, false)
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "reserve timed out: ${e.message}")
        Reserve.ERROR
    }

    companion object {
        private const val TAG = "UniqueIdManager"
        private const val KEY_ID = "my_call_id"
        const val DEFAULT_LENGTH = 7
        private const val MAX_ATTEMPTS = 12
    }
}

/** Pure number rules (unit-tested). */
object IdFormat {
    const val MIN = 6
    const val MAX = 8

    /** First digit 1-9 so the number never loses a leading zero when typed or spoken. */
    fun generate(rnd: java.util.Random, length: Int = UniqueIdManager.DEFAULT_LENGTH): String {
        val n = length.coerceIn(MIN, MAX)
        val sb = StringBuilder(n)
        sb.append(1 + rnd.nextInt(9))
        repeat(n - 1) { sb.append(rnd.nextInt(10)) }
        return sb.toString()
    }

    fun isValid(id: String?): Boolean = id != null && id.length in MIN..MAX && id.all { it in '0'..'9' } && id[0] != '0'

    /** Strips spaces, dashes and other separators people type or paste: "739 104" -> "739104". */
    fun normalize(raw: String): String = raw.filter { it.isDigit() }

    /** "7391042" -> "739 1042", "739104" -> "739 104", "73910425" -> "7391 0425". */
    fun pretty(id: String): String = when (id.length) {
        6 -> id.substring(0, 3) + " " + id.substring(3)
        7 -> id.substring(0, 3) + " " + id.substring(3)
        8 -> id.substring(0, 4) + " " + id.substring(4)
        else -> id
    }
}
