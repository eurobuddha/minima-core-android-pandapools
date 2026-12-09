package com.eurobuddha.pandapools;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;
import com.eurobuddha.minimaapi.MinimaAPI;
import com.eurobuddha.minimaapi.MinimaAPIListener;

/**
 * Thin wrapper around the Minima Core native IPC SDK.
 *
 * - Holds the single {@link MinimaAPI} instance (which auto-registers this app with the node).
 * - Runs node commands and delivers the result back ON THE MAIN THREAD (the raw SDK callback
 *   arrives on the broadcast-receiver thread), with a timeout so a missing/stopped node
 *   surfaces an error instead of hanging.
 * - Detects the "app not enabled in Minima Core" reply and routes it to a pairing listener
 *   so the UI can show the approve-me banner.
 */
public class NodeApi implements com.eurobuddha.account.Transport {

    /** The shared Trading Account takes PandaPools' settings before any Account.get (Account refuses until then). */
    static { com.eurobuddha.account.Account.configure(PandaPoolsAccount.config()); }

    /** A node reply; the same shape as the shared account's {@link com.eurobuddha.account.Transport.Reply}. */
    public interface Cb extends com.eurobuddha.account.Transport.Reply {}

    /** Wallet verb with no Trading Account (and no node-key pools to finish): nothing is sent. */
    public static final String ERR_NO_ACCOUNT = "Set up your Trading Account first (PandaPools signs with its own keys, never your node's).";

    public interface PairingListener {
        void onEnabled(boolean enabled);
    }

    /** Returned as the error message when the node says we are not enabled yet. */
    public static final String ERR_NOT_ENABLED = "NOT_ENABLED";

    /** Returned as the error message when the node dropped an over-256KB reply (see {@link #cmd}). */
    public static final String ERR_TOO_LONG = "TOO_LONG";

    public static final String ERR_WRITE_UNCERTAIN = "The node has not confirmed the outcome of a previous write. "
            + "It may still complete. New signing is paused. Check Activity and use Wallet → Resolve interrupted write.";
    private static final String WRITE_PREFS = "pandapools_write_safety";
    private boolean destroyRequested;
    private static String activeWrite = "";
    private static volatile boolean failedWriteAcknowledgement;
    Context context() { return mContext.getApplicationContext(); }

    /** True when this phone signs (the Trading Account) and every post must fit the node link (0.10.30). */
    public boolean phoneSigns() { return com.eurobuddha.account.Account.exists(context()); }

    static boolean writesFunds(String command) {
        String verb = command == null ? "" : command.trim().split("\\s+", 2)[0];
        return verb.equals("sign") || verb.equals("txnsign") || verb.equals("txnpost") || verb.equals("send")
                || verb.equals("consolidate") || verb.equals("tokencreate");
    }
    private android.content.SharedPreferences writePrefs() {
        return mContext.getSharedPreferences(WRITE_PREFS, Context.MODE_PRIVATE);
    }
    private boolean hasPendingWrite() { return failedWriteAcknowledgement || !writePrefs().getString("pending", "").isEmpty(); }
    public boolean hasInterruptedWrite() { return hasPendingWrite() && activeWrite.isEmpty(); }
    /** Only invoked after the user's explicit restart-and-reconcile confirmation. */
    public String interruptedWriteId() { return writePrefs().getString("pending", ""); }
    public boolean acknowledgeInterruptedWrite(String expected) {
        String previous = interruptedWriteId();
        String marker = previous.isEmpty() ? java.util.UUID.randomUUID().toString() : previous;
        return acknowledgeReviewedWrite(expected, previous, activeWrite,
                () -> writePrefs().edit().remove("pending").commit(),
                () -> writePrefs().edit().putString("pending", marker).commit());
    }

    /** UI and node callbacks run on the main Looper. Consent applies only to the reviewed marker. */
    static boolean acknowledgeReviewedWrite(String expected, String current, String active,
                                            java.util.function.BooleanSupplier clear, Runnable rollback) {
        if (expected == null || !expected.equals(current) || !active.isEmpty()) return false;
        return commitWriteAcknowledgement(clear, rollback);
    }

    static boolean commitWriteAcknowledgement(java.util.function.BooleanSupplier clear, Runnable rollback) {
        failedWriteAcknowledgement = true;
        try { if (clear.getAsBoolean()) { failedWriteAcknowledgement = false; return true; } }
        catch (Exception e) { /* keep process latch */ }
        try { rollback.run(); } catch (Exception e) { /* keep process latch */ }
        return false;
    }
    static boolean writeAcknowledgementFailed() { return failedWriteAcknowledgement; }

    private static final long READ_TIMEOUT_MS = 30000;
    private static final long WRITE_TIMEOUT_MS = 180000;   // build + proof-of-work + post is slow on mobile

    /** Transaction/PoW commands can take a long time on a phone; reads are quick. */
    private static long timeoutFor(String command) {
        String c = command == null ? "" : command.trim();
        // postfrom / txnimport: the Trading Account's ONE write (its signed transaction) takes the write timeout too
        if (c.startsWith("backup ") || writesFunds(c) || c.startsWith("postfrom") || c.startsWith("txnimport") || c.equals("newaddress") || c.equals(BlockOwnerRecovery.MODE_COMMAND) || c.startsWith("txnsign")
                || c.startsWith("txnpost") || c.startsWith("tokencreate") || c.startsWith("txnbasics")) {
            return WRITE_TIMEOUT_MS;
        }
        return READ_TIMEOUT_MS;
    }

    private final NodeTransport mApi;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final PairingListener mPairing;
    private Boolean pairingEnabled;
    private final Context mContext;
    // Pending timeout Runnables (main-thread only) so they can be cancelled on destroy.
    private final java.util.HashSet<Runnable> mPending = new java.util.HashSet<>();
    private boolean mReleased = false;
    // Shared by Activity/service SDK instances. Large history replies must not arrive in the same
    // burst as every pool's coin query. This reduces Binder pressure; it is not a per-reply byte cap.
    private static final SerialQueue IPC_QUEUE = new SerialQueue();
    private int queuedCommands;

    public NodeApi(Context ctx, PairingListener pairing) {
        mContext = ctx;
        mPairing = pairing;
        // The transport registers with the node and probes access using status.
        mApi = new NodeTransport(ctx, new MinimaAPIListener() {
            @Override
            public void response(JSONObject zResponse) {
                final boolean enabled = zResponse.optBoolean("enabled", false);
                mMain.post(() -> {
                    updatePairing(enabled);
                });
            }
        });
    }

    /** Notify only on transitions: the UI refreshes pools when pairing becomes enabled. */
    private void updatePairing(boolean enabled) {
        if (dead() || mReleased || Boolean.valueOf(enabled).equals(pairingEnabled)) return;
        pairingEnabled = enabled;
        if (mPairing != null) mPairing.onEnabled(enabled);
    }

    /** True once the hosting Activity is gone — don't deliver callbacks into dead views. */
    private boolean dead() {
        return mContext instanceof Activity
                && (((Activity) mContext).isFinishing() || ((Activity) mContext).isDestroyed());
    }

    /** The node's over-limit stub: {@code status:false} with a String {@code response} containing "too long".
     *  The node discards any command reply over 256,000 characters and returns this instead of the data. */
    private static boolean isTooLong(JSONObject j) {
        if (j == null || j.optBoolean("status", true)) return false;
        Object r = j.opt("response");
        if (!(r instanceof String)) return false;
        String s = ((String) r).toLowerCase();
        // match the current wording ("Result too long!") and the size cap itself, so a reworded message
        // still trips the guard as long as the byte-cap marker is present.
        return s.contains("too long") || s.contains("max(256000)");
    }

    /** Existing admin-gated FILE service; bytes travel through content URIs, never Binder payloads. */
    public void file(String action, String path, String newPath, android.net.Uri uri, Cb cb) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mMain.post(() -> file(action,path,newPath,uri,cb)); return; }
        if (mReleased) { cb.onError("Node connection closed."); return; }
        queuedCommands++;
        IPC_QUEUE.submit(finish -> {
            final boolean[] delivered = {false};
            final Runnable[] timer = new Runnable[1];
            java.util.function.Consumer<JSONObject> complete = reply -> {
                if (delivered[0]) return; delivered[0] = true;
                mMain.removeCallbacks(timer[0]); mPending.remove(timer[0]);
                try {
                    if (reply == null || reply.has("transporterror")) cb.onError("Node file access is unavailable. Check Admin permission and node version.");
                    else cb.onResult(reply);
                } finally { queuedCommands--; mMain.post(finish); finishDestroy(); }
            };
            timer[0] = () -> complete.accept(null); mPending.add(timer[0]); mMain.postDelayed(timer[0],180000);
            try { mApi.FileCommand(action,path,newPath,uri,reply -> mMain.post(() -> complete.accept(reply))); }
            catch (RuntimeException failed) { complete.accept(null); }
        });
    }

    /** One fund write's journal state when the Trading Account posts it (the shim Dexicon uses for this engine): the
     *  signing-revision check and the pending-write marker run exactly ONCE, right before the post. */
    private final class Write {
        final String command, writeId = java.util.UUID.randomUUID().toString();
        final boolean funds;
        final long signingRevision;
        boolean dispatched;
        String refusal;
        Write(String command) {
            this.command = command;
            this.funds = writesFunds(command) && !command.contains("dryrun:true");
            this.signingRevision = OwnPoolStore.signingRevision();
        }
        boolean admit() {
            if (!signingRevisionMatches(command, signingRevision)) { refusal = "Pool signing state changed while this command was queued. Nothing sent; review recovery state and retry."; return false; }
            if (funds) {
                if (hasPendingWrite()) { refusal = ERR_WRITE_UNCERTAIN; return false; }
                // Persist BEFORE the post: process death must not silently permit a second signing request.
                if (!writePrefs().edit().putString("pending", writeId).commit()) { refusal = "Could not save the transaction safety marker. Nothing was sent."; return false; }
                activeWrite = writeId;
            }
            dispatched = true;
            return true;
        }
        void settled(boolean complete) {
            if (!funds || !dispatched) return;
            if (writeId.equals(activeWrite)) activeWrite = "";
            if (complete && writeId.equals(writePrefs().getString("pending", ""))) writePrefs().edit().remove("pending").commit();
        }
        void uncertain() { if (writeId.equals(activeWrite)) activeWrite = ""; }
    }

    /** Every command: the Trading Account answers wallet / txn verbs in-app (only a signed postfrom reaches the node);
     *  routed BEFORE the IPC queue — the account's own node calls go through that queue. */
    public void cmd(String command, Cb cb) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mMain.post(() -> cmd(command, cb)); return; }
        if (command == null || command.trim().isEmpty()) { if (cb != null) cb.onError("Empty node command."); return; }
        if (mReleased) { if (cb != null) cb.onError("Node connection closed."); return; }
        switch (com.eurobuddha.account.Account.route(mContext, this, command)) {
            case ACCOUNT: { viaAccount(command, cb); return; }
            case NO_ACCOUNT:
                if (!PandaPoolsAccount.legacyPools(mContext)) { if (cb != null) mMain.post(() -> cb.onError(ERR_NO_ACCOUNT)); return; }
                break;   // node-key pools from before the account settle the old way until they are closed
            default: break;
        }
        nodeCmd(command, null, cb);
    }

    private void viaAccount(String command, Cb cb) {
        final Write w = new Write(command);
        queuedCommands++;   // the account may still be posting: never release the transport underneath it
        com.eurobuddha.account.Account.get(mContext, this).submit(this, command, w::admit, timeoutFor(command), new com.eurobuddha.account.Transport.Reply() {
            public void onResult(JSONObject reply) {
                try {
                    w.settled(isCompleteReply(reply));
                    if (cb == null) return;
                    try { cb.onResult(reply); }
                    catch (RuntimeException callbackFailure) {   // a posted write must never become a safe-to-retry failure
                        if (w.funds) writePrefs().edit().putString("pending", java.util.UUID.randomUUID().toString()).commit();
                        try { cb.onError(w.funds ? ERR_WRITE_UNCERTAIN : "Bad node reply"); } catch (RuntimeException ignored) { }
                    }
                } finally { queuedCommands--; finishDestroy(); }
            }
            public void onError(String message) {
                try {
                    String m = message;
                    if (!w.dispatched) m = w.refusal != null ? w.refusal : message;                // never left the phone
                    else if (ERR_NOT_ENABLED.equals(message)) w.settled(true);                   // the node answered: not run
                    else if (w.funds) {                                                           // may have run: keep the marker
                        w.uncertain();
                        // the account's UNCERTAIN names the transaction and every coin in full: keep them for the user
                        m = ERR_WRITE_UNCERTAIN + (message != null && message.startsWith("UNCERTAIN") ? "\n\n" + message : "");
                    }
                    if (cb != null) try { cb.onError(m); } catch (RuntimeException ignored) { }
                } finally { queuedCommands--; finishDestroy(); }
            }
        });
    }

    /** Straight to the node: the Trading Account reaches it only through this (reads, newscript, the signed postfrom). */
    @Override public void cmdDirect(String command, java.util.function.BooleanSupplier guard, long timeoutMs, com.eurobuddha.account.Transport.Reply reply) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mMain.post(() -> cmdDirect(command, guard, timeoutMs, reply)); return; }
        nodeCmd(command, guard, reply == null ? null : new Cb() {
            public void onResult(JSONObject j) { reply.onResult(j); }
            public void onError(String m) { reply.onError(m); }
        });
    }

    /** {@code guard} (may be null) runs at the HEAD of the queue, right before the command is sent: false = not sent. */
    private void nodeCmd(String command, java.util.function.BooleanSupplier guard, Cb cb) {
        if (mReleased) { if (cb != null) cb.onError("Node connection closed."); return; }
        queuedCommands++;
        final long signingRevision = OwnPoolStore.signingRevision();
        IPC_QUEUE.submit(finish -> guarded(guard, command, signingRevision, new Cb() {
            private boolean delivered;
            public void onResult(JSONObject reply) { complete(reply, null); }
            public void onError(String message) { complete(null, message); }
            private void complete(JSONObject reply, String error) {
                if (delivered) return;
                delivered = true;
                try {
                    if (cb != null) {
                        if (error == null) cb.onResult(reply); else cb.onError(error);
                    }
                } catch (RuntimeException callbackFailure) {
                    // Preserve the previous wrapper's parser-error callback, while releasing this
                    // request only once. A posted write must never become a safe-to-retry failure.
                    boolean funds = writesFunds(command) && !command.contains("dryrun:true");
                    if (funds) writePrefs().edit().putString("pending", java.util.UUID.randomUUID().toString()).commit();
                    if (error == null && cb != null) {
                        try { cb.onError(funds ? ERR_WRITE_UNCERTAIN : "Bad node reply"); }
                        catch (RuntimeException ignored) { }
                    }
                } finally {
                    queuedCommands--;
                    // Yield to the Looper before starting another IPC request; finish consuming the
                    // current broadcast first. Child commands from the callback remain queued.
                    mMain.post(finish);
                    finishDestroy();
                }
            }
        }));
    }

    private void guarded(java.util.function.BooleanSupplier guard, String command, long signingRevision, Cb cb) {
        boolean go; try { go = guard == null || guard.getAsBoolean(); } catch (RuntimeException e) { go = false; }
        if (!go) { cb.onError("Market changed; refresh and try again. No command was sent."); return; }
        dispatch(command, signingRevision, cb);
    }

    private void dispatch(String command, long signingRevision, Cb cb) {
        if (mReleased) { cb.onError("Node connection closed."); return; }
        if (!signingRevisionMatches(command, signingRevision)) { cb.onError("Pool signing state changed while this command was queued. Nothing sent; review recovery state and retry."); return; }
        final boolean funds = writesFunds(command) && !command.contains("dryrun:true");
        final String writeId = java.util.UUID.randomUUID().toString();
        final String verb = command.trim().split("\\s+", 2)[0];
        android.util.Log.d("PandaPoolsIPC", writeId + " begin " + verb);
        if (funds) {
            if (hasPendingWrite()) { if (cb != null) cb.onError(ERR_WRITE_UNCERTAIN); return; }
            // Persist BEFORE dispatch: process death must not silently permit a second signing request.
            if (!writePrefs().edit().putString("pending", writeId).commit()) {
                if (cb != null) cb.onError("Could not save the transaction safety marker. Nothing was sent.");
                return;
            }
        }
        if (funds) activeWrite = writeId;
        final boolean[] done = {false};
        final Runnable[] ref = new Runnable[1];
        final Runnable timeout = () -> {
            mPending.remove(ref[0]);
            if (done[0]) return;
            done[0] = true;
            android.util.Log.w("PandaPoolsIPC", writeId + " timeout " + verb);
            if (funds && writeId.equals(activeWrite)) activeWrite = "";
            if (cb != null) cb.onError(funds ? ERR_WRITE_UNCERTAIN
                    : "Minima Core didn't respond. Is it installed, running and enabled?");
            finishDestroy();
        };
        ref[0] = timeout;
        mPending.add(timeout);
        mMain.postDelayed(timeout, timeoutFor(command));

        try { mApi.Command(command, new MinimaAPIListener() {
            @Override
            public void response(JSONObject zResponse) {
                mMain.post(() -> {
                    android.util.Log.d("PandaPoolsIPC", writeId + " reply " + verb + " status="
                            + (zResponse != null && zResponse.optBoolean("status", false))
                            + " chars=" + (zResponse == null ? 0 : zResponse.toString().length()));
                    // Even a late reply proves this command has returned from the node. Clear only
                    // its own marker; never clear a newer command's marker.
                    if (funds && writeId.equals(activeWrite)) activeWrite = "";
                    if (funds && isCompleteReply(zResponse) && !isTooLong(zResponse) && writeId.equals(writePrefs().getString("pending", "")))
                        writePrefs().edit().remove("pending").commit();
                    if (done[0]) return;
                    done[0] = true;
                    mMain.removeCallbacks(timeout);
                    mPending.remove(timeout);
                    // Finish an existing transaction chain even if its Activity was destroyed.

                    // Contain any exception a callback throws (most often JSON parsing of a large/odd reply)
                    // so it can't reach the main Looper and crash the whole app. On failure route to onError
                    // so the caller resets its loading state / shows a message instead of dying.
                    try {
                        if (!isCompleteReply(zResponse)) {
                            if (cb != null) cb.onError(funds ? ERR_WRITE_UNCERTAIN : zResponse == null
                                    ? "Incomplete node reply." : zResponse.optString("transporterror", "Incomplete node reply."));
                            return;
                        }
                        // "enabled":false only appears on the gating reply; real command
                        // responses omit the key, so default true.
                        if (!zResponse.optBoolean("enabled", true)) {
                            updatePairing(false);
                            if (cb != null) cb.onError(ERR_NOT_ENABLED);
                            return;
                        }
                        // The node CAPS any reply at 256,000 characters: an over-limit command returns a
                        // {"status":false,"response":"Result too long! MAX(256000)"} stub with NO data. Route it to
                        // onError(ERR_TOO_LONG) so a reader can shrink/retry or message — instead of parsing the
                        // stub's String `response` as an empty array and silently showing nothing.
                        if (isTooLong(zResponse)) { if (cb != null) cb.onError(funds ? ERR_WRITE_UNCERTAIN : ERR_TOO_LONG); return; }
                        // Users enable the app in Core while this Activity remains alive. Its next
                        // successful read must clear the banner without needing a force-stop/reopen.
                        if (Boolean.TRUE.equals(zResponse.opt("status"))) updatePairing(true);
                        if (cb != null) cb.onResult(zResponse);
                    } catch (Throwable t) {
                        if (cb != null) { try { cb.onError("Bad node reply"); } catch (Throwable ignore) {} }
                    } finally { finishDestroy(); }
                });
            }
        }); } catch (RuntimeException dispatchFailure) {
            mMain.removeCallbacks(timeout);
            timeout.run();
        }
    }

    public void onDestroy() {
        destroyRequested = true;
        finishDestroy();
    }

    static boolean signingRevisionMatches(String command, long revision) {
        boolean sensitive = writesFunds(command) || command.startsWith("newscript trackall:false ")
                || command.startsWith("cointrack enable:false ");
        return !sensitive || revision == OwnPoolStore.signingRevision();
    }

    static boolean isCompleteReply(JSONObject reply) {
        return reply != null && !TxPost.truthy(reply, "pending") && (reply.opt("status") instanceof Boolean
                || Boolean.FALSE.equals(reply.opt("enabled")));
    }

    private void finishDestroy() {
        // An in-flight chain still owns the SDK until its final callback; destroying it mid-sign
        // previously dropped callbacks and left the process-wide queue stuck.
        if (!destroyRequested || queuedCommands != 0 || !mPending.isEmpty() || mReleased) return;
        mReleased = true;
        if (mApi != null) mApi.onDestroy();
    }
}
