package io.github.rinthematrix.coffy;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.database.Cursor;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Coffy : application Android autonome.
 * Le code de l'application (chiffré) est embarqué et affiché dans une WebView sur une origine https locale ;
 * aucune page extérieure n'est chargée dans la WebView. L'empreinte protège la clé de données grâce
 * au coffre-fort matériel d'Android (Keystore) : la clé AES ne sort jamais du téléphone.
 */
public class MainActivity extends AppCompatActivity {
    static final String HOST = "appassets.androidplatform.net";
    static final String START = "https://" + HOST + "/assets/index.html";
    static final String KEY_ALIAS = "coffy_bio_v1";
    static final java.util.List<String> NET = java.util.Arrays.asList("rinthematrix.github.io", "fonts.googleapis.com", "fonts.gstatic.com");
    private static WebResourceResponse blocked() { return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked", new HashMap<>(), null); }
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private String saveId, saveText, dirId;
    private ActivityResultLauncher<Intent> pickFile, saveFile, pickDir;
    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html"); MIME.put("js", "text/javascript"); MIME.put("mjs", "text/javascript");
        MIME.put("json", "application/json"); MIME.put("enc", "application/json"); MIME.put("webmanifest", "application/json");
        MIME.put("png", "image/png"); MIME.put("txt", "text/plain"); MIME.put("css", "text/css");
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        WebView.setWebContentsDebuggingEnabled(false);
        // aperçu masqué dans la liste des applications récentes (les captures d'écran volontaires restent possibles)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false);
        web = new WebView(this);
        setContentView(web);

        pickFile = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), r -> {
            if (fileCallback == null) return;
            Uri[] res = null;
            Intent d = r.getData();
            if (r.getResultCode() == Activity.RESULT_OK && d != null) {
                if (d.getClipData() != null) {
                    res = new Uri[d.getClipData().getItemCount()];
                    for (int i = 0; i < res.length; i++) res[i] = d.getClipData().getItemAt(i).getUri();
                } else if (d.getData() != null) res = new Uri[]{d.getData()};
            }
            picked.clear();
            java.util.Set<String> twice = new java.util.HashSet<>();
            if (res != null) for (Uri u : res) { String n = docName(u); if (n != null && picked.put(n, u) != null) twice.add(n); }
            for (String n : twice) picked.remove(n); // même nom deux fois : on ne saurait pas lequel effacer
            fileCallback.onReceiveValue(res);
            fileCallback = null;
        });
        saveFile = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), r -> {
            String id = saveId, txt = saveText;
            saveId = null; saveText = null;
            if (id == null) return;
            if (r.getResultCode() != Activity.RESULT_OK || r.getData() == null || r.getData().getData() == null) { reply(id, false, "cancel"); return; }
            try (OutputStream os = getContentResolver().openOutputStream(r.getData().getData(), "wt")) {
                os.write(txt.getBytes(StandardCharsets.UTF_8));
                reply(id, true, "ok");
            } catch (Exception e) { reply(id, false, "write"); }
        });

        // dossier d'import automatique : accès limité au seul dossier choisi, conservé entre les lancements
        pickDir = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), r -> {
            String id = dirId; dirId = null;
            if (id == null) return;
            Uri u = r.getResultCode() == Activity.RESULT_OK && r.getData() != null ? r.getData().getData() : null;
            if (u == null) { reply(id, false, "cancel"); return; }
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                releaseDir();
                dirPrefs().edit().putString("tree", u.toString()).apply();
                reply(id, true, dirName(u));
            } catch (Exception e) { reply(id, false, "perm"); }
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setSupportMultipleWindows(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                // hors des fichiers embarqués, seules les adresses utiles à Coffy sont joignables (mises à jour, taux, polices)
                if (!HOST.equals(u.getHost())) return "https".equals(u.getScheme()) && NET.contains(u.getHost()) ? null : blocked();
                if (u.getPath() == null || !u.getPath().startsWith("/assets/")) return blocked();
                String path = u.getPath().substring("/assets/".length());
                if (path.contains("..")) return blocked();
                try {
                    InputStream in = getAssets().open(path);
                    String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase();
                    String mime = MIME.containsKey(ext) ? MIME.get(ext) : "application/octet-stream";
                    WebResourceResponse res = new WebResourceResponse(mime, "utf-8", in);
                    Map<String, String> h = new HashMap<>();
                    h.put("Cache-Control", "no-store");
                    res.setResponseHeaders(h);
                    return res;
                } catch (Exception e) {
                    return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", new HashMap<>(), null);
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost()) && "https".equals(u.getScheme())) return false;
                // liens extérieurs : ouverts hors de Coffy, jamais dans la WebView
                if ("https".equals(u.getScheme())) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                i.setType("*/*");
                if (p.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { pickFile.launch(i); } catch (Exception e) { fileCallback = null; return false; }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "CoffyNative");

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                web.evaluateJavascript("(window.__coffyBack&&window.__coffyBack())?1:0", v -> {
                    if (!"1".equals(v)) finish();
                });
            }
        });

        // toujours repartir de l'écran de déverrouillage : aucun état de page n'est confié au système
        web.loadUrl(START);
    }

    private void reply(String id, boolean ok, String val) {
        String js = "window.__natCb&&window.__natCb(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(val == null ? "" : val) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private SharedPreferences dirPrefs() { return getSharedPreferences("coffy_dir", MODE_PRIVATE); }
    /** Fichiers choisis au dernier import manuel (nom → document), pour proposer de supprimer l'original */
    private final java.util.Map<String, Uri> picked = java.util.Collections.synchronizedMap(new java.util.HashMap<>());
    private String docName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return null;
    }
    private final java.util.Set<String> listed = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private Uri dirTree() { String t = dirPrefs().getString("tree", null); return t == null ? null : Uri.parse(t); }
    private void releaseDir() {
        Uri t = dirTree();
        if (t != null) try { getContentResolver().releasePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION); } catch (Exception ignored) { }
        listed.clear();
        dirPrefs().edit().clear().apply();
    }
    private String dirName(Uri tree) {
        try (Cursor c = getContentResolver().query(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return "Dossier";
    }
    /** Le document doit appartenir au dossier autorisé (jamais un autre fichier du téléphone). */
    private Uri child(String docId) {
        Uri t = dirTree();
        if (t == null || docId == null) return null;
        if (!listed.contains(docId)) return null;
        return DocumentsContract.buildDocumentUriUsingTree(t, docId);
    }

    private SharedPreferences prefs() { return getSharedPreferences("coffy_bio", MODE_PRIVATE); }

    private SecretKey bioKey(boolean create) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) return (SecretKey) ks.getKey(KEY_ALIAS, null);
        if (!create) return null;
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true);
        if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG);
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(b.build());
        return g.generateKey();
    }

    private void deleteBio() {
        try { KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); ks.deleteEntry(KEY_ALIAS); } catch (Exception ignored) { }
        prefs().edit().clear().apply();
    }

    private void prompt(String id, Cipher c, String subtitle, BiometricPrompt.AuthenticationCallback cb) {
        runOnUiThread(() -> {
            BiometricPrompt bp = new BiometricPrompt(this, ContextCompat.getMainExecutor(this), cb);
            BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Coffy").setSubtitle(subtitle).setNegativeButtonText("Annuler")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG).build();
            bp.authenticate(info, new BiometricPrompt.CryptoObject(c));
        });
    }

    /** Pont appelé par le code de Coffy (même origine locale uniquement). */
    class Bridge {
        @JavascriptInterface
        public String dirInfo() {
            Uri t = dirTree();
            if (t == null) return "";
            boolean ok = false;
            for (android.content.UriPermission p : getContentResolver().getPersistedUriPermissions()) if (p.getUri().equals(t) && p.isReadPermission()) ok = true;
            if (!ok) { dirPrefs().edit().clear().apply(); return ""; }
            return dirName(t);
        }

        @JavascriptInterface
        public void dirPick(String id) {
            runOnUiThread(() -> {
                dirId = id;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { pickDir.launch(i); } catch (Exception e) { dirId = null; reply(id, false, "nopicker"); }
            });
        }

        @JavascriptInterface
        public void dirForget() { releaseDir(); }

        /** Noms des fichiers choisis au dernier import manuel */
        @JavascriptInterface
        public String pickedNames() { synchronized (picked) { return new JSONArray(picked.keySet()).toString(); } }

        /** Supprime du téléphone un fichier choisi au dernier import manuel (après accord de l'utilisateur dans Coffy) */
        @JavascriptInterface
        public void pickedDelete(String id, String name) {
            new Thread(() -> {
                Uri u = picked.get(name);
                if (u == null) { reply(id, false, "unknown"); return; }
                boolean ok = false;
                try { ok = DocumentsContract.deleteDocument(getContentResolver(), u); } catch (Exception ignored) { }
                if (!ok) try { ok = getContentResolver().delete(u, null, null) > 0; } catch (Exception ignored) { }
                if (ok) picked.remove(name);
                reply(id, ok, ok ? "" : "delete");
            }).start();
        }

        /** Liste des fichiers du dossier (premier niveau) : [{id,name,size,mtime}] */
        @JavascriptInterface
        public void dirList(String id) {
            new Thread(() -> {
                Uri t = dirTree();
                if (t == null) { reply(id, false, "nodir"); return; }
                JSONArray a = new JSONArray();
                listed.clear();
                Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(t, DocumentsContract.getTreeDocumentId(t));
                try (Cursor c = getContentResolver().query(kids, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
                    while (c != null && c.moveToNext()) {
                        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(4))) continue;
                        JSONObject o = new JSONObject();
                        listed.add(c.getString(0));
                        o.put("id", c.getString(0)); o.put("name", c.getString(1)); o.put("size", c.getLong(2)); o.put("mtime", c.getLong(3));
                        a.put(o);
                    }
                    reply(id, true, a.toString());
                } catch (Exception e) { reply(id, false, "list"); }
            }).start();
        }

        /** Contenu d'un fichier du dossier, en base64 (25 Mo au plus) */
        @JavascriptInterface
        public void dirRead(String id, String docId) {
            new Thread(() -> {
                Uri u = child(docId);
                if (u == null) { reply(id, false, "denied"); return; }
                try (InputStream in = getContentResolver().openInputStream(u)) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[65536]; int n; long tot = 0;
                    while ((n = in.read(buf)) > 0) { tot += n; if (tot > 25_000_000L) { reply(id, false, "size"); return; } bo.write(buf, 0, n); }
                    reply(id, true, Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                } catch (Exception e) { reply(id, false, "read"); }
            }).start();
        }

        @JavascriptInterface
        public void dirDelete(String id, String docId) {
            new Thread(() -> {
                Uri u = child(docId);
                if (u == null) { reply(id, false, "denied"); return; }
                try { reply(id, DocumentsContract.deleteDocument(getContentResolver(), u), ""); } catch (Exception e) { reply(id, false, "delete"); }
            }).start();
        }

        @JavascriptInterface
        public boolean bioAvailable() {
            return BiometricManager.from(MainActivity.this).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS;
        }

        @JavascriptInterface
        public boolean bioEnrolled() { return prefs().contains("ct"); }

        @JavascriptInterface
        public void bioEnroll(String id, String dataB64) {
            try {
                deleteBio();
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, bioKey(true));
                byte[] data = Base64.decode(dataB64, Base64.NO_WRAP);
                prompt(id, c, "Activer le déverrouillage par empreinte", new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                        try {
                            Cipher cc = r.getCryptoObject().getCipher();
                            byte[] ct = cc.doFinal(data);
                            prefs().edit().putString("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
                                    .putString("iv", Base64.encodeToString(cc.getIV(), Base64.NO_WRAP)).apply();
                            reply(id, true, "ok");
                        } catch (Exception e) { reply(id, false, "crypto"); }
                        java.util.Arrays.fill(data, (byte) 0);
                    }
                    @Override public void onAuthenticationError(int code, CharSequence msg) { reply(id, false, "cancel:" + msg); }
                });
            } catch (Exception e) { reply(id, false, "init:" + e.getClass().getSimpleName()); }
        }

        @JavascriptInterface
        public void bioUnlock(String id) {
            try {
                String ct = prefs().getString("ct", null), iv = prefs().getString("iv", null);
                SecretKey k = bioKey(false);
                if (ct == null || iv == null || k == null) { reply(id, false, "absent"); return; }
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                try {
                    c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
                } catch (KeyPermanentlyInvalidatedException e) { deleteBio(); reply(id, false, "invalidated"); return; }
                prompt(id, c, "Déverrouiller vos comptes", new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                        try {
                            byte[] out = r.getCryptoObject().getCipher().doFinal(Base64.decode(ct, Base64.NO_WRAP));
                            reply(id, true, Base64.encodeToString(out, Base64.NO_WRAP));
                            java.util.Arrays.fill(out, (byte) 0);
                        } catch (Exception e) { reply(id, false, "crypto"); }
                    }
                    @Override public void onAuthenticationError(int code, CharSequence msg) { reply(id, false, "cancel:" + msg); }
                });
            } catch (Exception e) { reply(id, false, "init:" + e.getClass().getSimpleName()); }
        }

        @JavascriptInterface
        public void bioReset() { deleteBio(); }

        @JavascriptInterface
        public void saveFile(String id, String name, String text) {
            runOnUiThread(() -> {
                saveId = id; saveText = text;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/octet-stream");
                i.putExtra(Intent.EXTRA_TITLE, name);
                try { saveFile.launch(i); } catch (Exception e) { saveId = null; saveText = null; reply(id, false, "nopicker"); }
            });
        }
    }
}
