package com.amirjon.callcore

import android.content.Context
import android.util.Log
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.MutableData
import com.google.firebase.database.ServerValue
import com.google.firebase.database.Transaction
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import org.webrtc.IceCandidate
import kotlin.coroutines.resume

/**
 * 1-to-1 call signaling over Firebase Realtime Database.
 *
 * Layout (see README for the security rules):
 *   ids/{number}                 {uid, role, createdAt}           unique number reservation
 *   presence/{number}            {online, at}                     green dot in the phonebook
 *   inbox/{calleeNumber}         {callId, from, at}               "your phone is ringing" pointer (one at a time = busy detection)
 *   calls/{callId}               {from, to, fromName, state, createdAt, offer{type,sdp}, answer{type,sdp}, endedBy}
 *   calls/{callId}/ice/caller/{key}{c, m, i}                        caller ICE candidates (trickle)
 *   calls/{callId}/ice/callee/{key}{c, m, i}                        callee ICE candidates
 *
 * state: ringing -> accepted -> ended | declined | busy | missed
 */
class SignalingClient(ctx: Context, private val myId: String) {

    private val app = ctx.applicationContext
    private val root: DatabaseReference = FirebaseGate.root(app) ?: throw IllegalStateException("Firebase is not configured")

    data class IncomingCall(val callId: String, val from: String, val fromName: String, val offerSdp: String, val createdAt: Long)

    data class CallSnapshot(val state: String, val answerSdp: String?, val endedBy: String?)

    enum class PlaceResult { OK, BUSY, ERROR }

    /** Removes a Firebase listener. */
    fun interface Registration { fun remove() }

    @Volatile private var serverOffset = 0L
    private val offsetListener = object : ValueEventListener {
        override fun onDataChange(s: DataSnapshot) { serverOffset = s.getValue(Long::class.java) ?: 0L }
        override fun onCancelled(e: DatabaseError) {}
    }

    init {
        root.child(".info/serverTimeOffset").addValueEventListener(offsetListener)
    }

    fun serverNow(): Long = System.currentTimeMillis() + serverOffset

    fun newCallId(): String = root.child("calls").push().key ?: System.currentTimeMillis().toString()

    // ------------------------------------------------------------------ numbers and presence

    /** true/false when known, null when the database could not be reached. */
    suspend fun numberExists(id: String): Boolean? = try {
        withTimeout(10_000) { root.child("ids").child(id).get().await().exists() }
    } catch (e: Exception) {
        Log.w(TAG, "numberExists($id): ${e.message}"); null
    }

    /** Marks this number online now and offline automatically when the connection drops. */
    fun goOnline() {
        val p = root.child("presence").child(myId)
        p.onDisconnect().setValue(mapOf("online" to false, "at" to ServerValue.TIMESTAMP))
        p.setValue(mapOf("online" to true, "at" to ServerValue.TIMESTAMP))
    }

    fun goOffline() {
        root.child("presence").child(myId).setValue(mapOf("online" to false, "at" to ServerValue.TIMESTAMP))
    }

    fun observePresence(id: String, onChange: (Boolean) -> Unit): Registration {
        val ref = root.child("presence").child(id).child("online")
        val l = object : ValueEventListener {
            override fun onDataChange(s: DataSnapshot) = onChange(s.getValue(Boolean::class.java) == true)
            override fun onCancelled(e: DatabaseError) = onChange(false)
        }
        ref.addValueEventListener(l)
        return Registration { ref.removeEventListener(l) }
    }

    // ------------------------------------------------------------------ caller side

    /**
     * Writes the call with its offer, then claims the callee's inbox atomically.
     * BUSY when the callee already has a fresh ringing/active call.
     */
    suspend fun placeCall(callId: String, to: String, fromName: String, offerSdp: String): PlaceResult {
        val call = root.child("calls").child(callId)
        return try {
            withTimeout(15_000) {
                call.setValue(
                    mapOf(
                        "from" to myId, "to" to to, "fromName" to fromName,
                        "state" to STATE_RINGING, "createdAt" to ServerValue.TIMESTAMP,
                        "offer" to mapOf("type" to "offer", "sdp" to offerSdp)
                    )
                ).await()
            }
            val claimed = claimInbox(to, callId)
            when (claimed) {
                true -> PlaceResult.OK
                false -> { call.child("state").setValue(STATE_BUSY); deleteCallLater(callId, 3_000); PlaceResult.BUSY }
                null -> { call.removeValue(); PlaceResult.ERROR }
            }
        } catch (e: Exception) {
            Log.w(TAG, "placeCall failed: ${e.message}")
            PlaceResult.ERROR
        }
    }

    /** true = claimed, false = busy, null = error. */
    private suspend fun claimInbox(to: String, callId: String): Boolean? = try {
        withTimeout(15_000) {
            suspendCancellableCoroutine { cont ->
                root.child("inbox").child(to).runTransaction(object : Transaction.Handler {
                    override fun doTransaction(cur: MutableData): Transaction.Result {
                        val existing = cur.child("callId").getValue(String::class.java)
                        val at = cur.child("at").getValue(Long::class.java) ?: 0L
                        val fresh = serverNow() - at < INBOX_STALE_MS
                        if (existing != null && existing != callId && fresh) return Transaction.abort()
                        cur.value = mapOf("callId" to callId, "from" to myId, "at" to serverNow())
                        return Transaction.success(cur)
                    }

                    override fun onComplete(error: DatabaseError?, committed: Boolean, s: DataSnapshot?) {
                        if (cont.isActive) cont.resume(if (error != null) null else committed)
                    }
                }, false)
            }
        }
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------ callee side

    /** Fires for every new call pointer in this number's inbox. */
    fun listenInbox(onIncoming: (IncomingCall) -> Unit): Registration {
        val ref = root.child("inbox").child(myId)
        var lastSeen: String? = null
        val l = object : ValueEventListener {
            override fun onDataChange(s: DataSnapshot) {
                val callId = s.child("callId").getValue(String::class.java) ?: return
                if (callId == lastSeen) return
                lastSeen = callId
                root.child("calls").child(callId).get().addOnSuccessListener { c ->
                    val state = c.child("state").getValue(String::class.java)
                    val to = c.child("to").getValue(String::class.java)
                    val from = c.child("from").getValue(String::class.java) ?: return@addOnSuccessListener
                    val createdAt = c.child("createdAt").getValue(Long::class.java) ?: 0L
                    val sdp = c.child("offer").child("sdp").getValue(String::class.java) ?: return@addOnSuccessListener
                    if (state != STATE_RINGING || to != myId) return@addOnSuccessListener
                    if (serverNow() - createdAt > INBOX_STALE_MS) { clearInbox(callId); return@addOnSuccessListener }
                    onIncoming(IncomingCall(callId, from, c.child("fromName").getValue(String::class.java).orEmpty(), sdp, createdAt))
                }.addOnFailureListener { Log.w(TAG, "could not read call $callId: ${it.message}") }
            }

            override fun onCancelled(e: DatabaseError) { Log.w(TAG, "inbox listener cancelled: ${e.message}") }
        }
        ref.addValueEventListener(l)
        return Registration { ref.removeEventListener(l) }
    }

    suspend fun answer(callId: String, answerSdp: String): Boolean = try {
        withTimeout(15_000) {
            root.child("calls").child(callId).updateChildren(
                mapOf("answer" to mapOf("type" to "answer", "sdp" to answerSdp), "state" to STATE_ACCEPTED)
            ).await()
        }
        true
    } catch (e: Exception) {
        Log.w(TAG, "answer failed: ${e.message}"); false
    }

    /** Removes this number's inbox pointer if it still points at [callId]. */
    fun clearInbox(callId: String) {
        root.child("inbox").child(myId).runTransaction(object : Transaction.Handler {
            override fun doTransaction(cur: MutableData): Transaction.Result {
                if (cur.child("callId").getValue(String::class.java) == callId) cur.value = null
                return Transaction.success(cur)
            }
            override fun onComplete(error: DatabaseError?, committed: Boolean, s: DataSnapshot?) {}
        }, false)
    }

    // ------------------------------------------------------------------ both sides

    fun setState(callId: String, state: String) {
        root.child("calls").child(callId).updateChildren(mapOf("state" to state, "endedBy" to myId))
    }

    fun observeCall(callId: String, onUpdate: (CallSnapshot) -> Unit): Registration {
        val ref = root.child("calls").child(callId)
        val l = object : ValueEventListener {
            override fun onDataChange(s: DataSnapshot) {
                if (!s.exists()) { onUpdate(CallSnapshot(STATE_ENDED, null, null)); return }
                onUpdate(
                    CallSnapshot(
                        s.child("state").getValue(String::class.java) ?: STATE_ENDED,
                        s.child("answer").child("sdp").getValue(String::class.java),
                        s.child("endedBy").getValue(String::class.java)
                    )
                )
            }
            override fun onCancelled(e: DatabaseError) { Log.w(TAG, "call listener cancelled: ${e.message}") }
        }
        ref.addValueEventListener(l)
        return Registration { ref.removeEventListener(l) }
    }

    fun sendIce(callId: String, asCaller: Boolean, c: IceCandidate) {
        root.child("calls").child(callId).child("ice").child(if (asCaller) "caller" else "callee").push()
            .setValue(mapOf("c" to c.sdp, "m" to c.sdpMid, "i" to c.sdpMLineIndex))
    }

    /** Streams the *other* side's candidates, including the ones already written. */
    fun observeRemoteIce(callId: String, remoteIsCaller: Boolean, onCandidate: (IceCandidate) -> Unit): Registration {
        val ref = root.child("calls").child(callId).child("ice").child(if (remoteIsCaller) "caller" else "callee")
        val l = object : ChildEventListener {
            override fun onChildAdded(s: DataSnapshot, prev: String?) {
                val sdp = s.child("c").getValue(String::class.java) ?: return
                val mid = s.child("m").getValue(String::class.java) ?: ""
                val idx = s.child("i").getValue(Int::class.java) ?: 0
                onCandidate(IceCandidate(mid, idx, sdp))
            }
            override fun onChildChanged(s: DataSnapshot, prev: String?) {}
            override fun onChildRemoved(s: DataSnapshot) {}
            override fun onChildMoved(s: DataSnapshot, prev: String?) {}
            override fun onCancelled(e: DatabaseError) {}
        }
        ref.addChildEventListener(l)
        return Registration { ref.removeEventListener(l) }
    }

    /** The caller deletes the call node a few seconds after the end so the callee sees the final state first. */
    fun deleteCallLater(callId: String, delayMs: Long = 8_000) {
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            root.child("calls").child(callId).removeValue()
            // also clear the callee's inbox pointer if the callee never did
        }, delayMs)
    }

    fun clearInboxOf(to: String, callId: String) {
        root.child("inbox").child(to).runTransaction(object : Transaction.Handler {
            override fun doTransaction(cur: MutableData): Transaction.Result {
                if (cur.child("callId").getValue(String::class.java) == callId) cur.value = null
                return Transaction.success(cur)
            }
            override fun onComplete(error: DatabaseError?, committed: Boolean, s: DataSnapshot?) {}
        }, false)
    }

    fun release() {
        root.child(".info/serverTimeOffset").removeEventListener(offsetListener)
    }

    companion object {
        private const val TAG = "SignalingClient"
        const val STATE_RINGING = "ringing"
        const val STATE_ACCEPTED = "accepted"
        const val STATE_DECLINED = "declined"
        const val STATE_BUSY = "busy"
        const val STATE_ENDED = "ended"
        const val STATE_MISSED = "missed"
        /** A ringing pointer older than this is treated as left over from a crash. */
        const val INBOX_STALE_MS = 75_000L
    }
}
