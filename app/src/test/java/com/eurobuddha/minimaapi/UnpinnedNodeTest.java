package com.eurobuddha.minimaapi;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import org.json.JSONObject;
import org.junit.Test;
import org.mockito.MockedConstruction;
import java.util.*;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Review 23 Nov 2026 (MAJOR-C): PandaPools' old SDK (minimaapi.aar) did not pin the node's signer, so any app installed
 *  under an unclaimed node package name could win discovery and answer every command (in node-seed setup: an
 *  attacker-chosen seedrandom base). With the vendored SDK, a package whose signer is not a known Minima build is never
 *  sent the pairing ids, never registers, and never receives a command. */
public class UnpinnedNodeTest {
    static final String IMPOSTOR = MinimaAPIMessages.OFFICIAL_PACKAGE;   // e.g. an app installed as org.minima.core
    static final int NODES = MinimaAPIMessages.NODES.length;
    @org.junit.BeforeClass public static void trustAllButTheImpostor() { MinimaAPI.trustCheck = (c, p) -> !IMPOSTOR.equals(p); }
    @org.junit.AfterClass public static void restoreTrust() { MinimaAPI.trustCheck = MinimaAPIMessages::trusted; }

    @Test public void anUnpinnedPackageNeverRegistersNorReceivesACommand() throws Exception {
        List<Runnable> timers = new ArrayList<>();
        List<Intent> broadcasts = new ArrayList<>();
        Context context = mock(Context.class);
        SharedPreferences prefs = mock(SharedPreferences.class);
        when(context.getPackageName()).thenReturn("com.eurobuddha.pandapools");
        when(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs);
        when(prefs.getString(eq("myapp_uid"), anyString())).thenReturn("0x"+"ab".repeat(16));
        when(prefs.getString(eq("minima_uid"), anyString())).thenReturn("0x"+"cd".repeat(16));
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(prefs.edit()).thenReturn(editor);
        when(editor.putString(anyString(), anyString())).thenReturn(editor);
        when(editor.commit()).thenReturn(true);
        doAnswer(i -> { broadcasts.add(i.getArgument(0)); return null; }).when(context).sendBroadcast(any());
        try (org.mockito.MockedStatic<android.os.Looper> looper = mockStatic(android.os.Looper.class);
             org.mockito.MockedStatic<androidx.core.content.ContextCompat> receiver = mockStatic(androidx.core.content.ContextCompat.class);
             MockedConstruction<android.content.IntentFilter> filters = mockConstruction(android.content.IntentFilter.class);
             MockedConstruction<MinimaAPIReceive> callbacks = mockConstruction(MinimaAPIReceive.class);
             MockedConstruction<Handler> handlers = mockConstruction(Handler.class, (h, c) -> {
            when(h.post(any())).thenAnswer(i -> { ((Runnable)i.getArgument(0)).run(); return true; });
            when(h.postDelayed(any(), anyLong())).thenAnswer(i -> { if ((Long)i.getArgument(1) == 1500L) timers.add(i.getArgument(0)); return true; });
        }); MockedConstruction<Intent> intents = mockConstruction(Intent.class, (intent, construction) -> {
            Map<String, String> extras = new HashMap<>();
            String[] target = {null};
            when(intent.getAction()).thenReturn(construction.arguments().isEmpty() ? "" : (String)construction.arguments().get(0));
            when(intent.setPackage(anyString())).thenAnswer(i -> { target[0] = i.getArgument(0); return intent; });
            when(intent.getPackage()).thenAnswer(i -> target[0]);
            when(intent.putExtra(anyString(), anyString())).thenAnswer(i -> { extras.put(i.getArgument(0), i.getArgument(1)); return intent; });
            when(intent.getStringExtra(anyString())).thenAnswer(i -> extras.get(i.getArgument(0)));
        })) {
            MinimaAPI api = new MinimaAPI(context, null);
            try {
                List<JSONObject> replies = new ArrayList<>();
                api.Command("seedrandom modifier:dexicon-account-v1", replies::add);
                for (Intent b : broadcasts) assertNotEquals("the pairing ids never reach an unpinned package", IMPOSTOR, b.getPackage());
                assertEquals(NODES - 1, broadcasts.size());
                // the impostor answers anyway, under the id it would have been given: there is none to match
                String p = MinimaAPIMessages.prefixOf(IMPOSTOR);
                Intent forged = new Intent(MinimaAPIMessages.key(p, "RESPONSE"));
                forged.putExtra(MinimaAPIMessages.key(p, "REGISTER_MINIMAID"), "0x"+"cd".repeat(16));
                forged.putExtra(MinimaAPIMessages.key(p, "RESPONSE_ID"), "0x"+"EE".repeat(16));
                forged.putExtra(MinimaAPIMessages.key(p, "RESPONSE_RESULT"), "{\"status\":true,\"response\":{\"seedrandom\":\"0x" + "66".repeat(32) + "\"}}");
                api.ResponseReceived(forged);
                timers.remove(0).run();
                assertEquals("no node: the command is refused, never sent", NODES - 1, broadcasts.size());
                assertEquals(1, replies.size());
                assertFalse(replies.get(0).toString(), replies.get(0).toString().contains("66666666"));
                assertTrue(replies.get(0).has("transporterror"));
            } finally { api.onDestroy(); }
        }
    }
}
