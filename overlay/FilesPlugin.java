package com.tem.minerador;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Base64;

import androidx.activity.result.ActivityResult;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Acesso a todos os arquivos: lista os videos, as legendas e os audios (dos videos) do aparelho
 * e le pedacos de arquivos para o app (o video em si toca pelo endereco local do Capacitor).
 */
@CapacitorPlugin(name = "Arquivos")
public class FilesPlugin extends Plugin {

    private static final Set<String> VID = setOf("mp4", "mkv", "webm", "m4v", "mov", "avi", "ts", "m2ts", "wmv", "flv", "3gp");
    private static final Set<String> AUD = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma");
    private static final Set<String> SUB = setOf("srt", "vtt", "ass", "ssa");

    private static final int MAX_VID = 6000;
    private static final int MAX_SUB = 6000;
    private static final int MAX_AUD = 12000;
    private static final long MAX_MS = 45000;

    /** miniaturas: uma de cada vez, para nao pesar no aparelho */
    private static final ExecutorService THUMBS = Executors.newSingleThreadExecutor();

    private static Set<String> setOf(String... a) {
        Set<String> s = new HashSet<>();
        for (String x : a) s.add(x);
        return s;
    }

    private boolean hasAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return ContextCompat.checkSelfPermission(getContext(), Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    @PluginMethod
    public void status(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", hasAccess());
        r.put("sdk", Build.VERSION.SDK_INT);
        call.resolve(r);
    }

    /** abre a tela do Android "Acesso a todos os arquivos" (ou pede a permissao antiga) */
    @PluginMethod
    public void request(PluginCall call) {
        JSObject r = new JSObject();
        if (hasAccess()) {
            r.put("granted", true);
            call.resolve(r);
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + getContext().getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    getContext().startActivity(i);
                } catch (Exception e) {
                    Intent j = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    j.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    getContext().startActivity(j);
                }
            } else {
                ActivityCompat.requestPermissions(getActivity(), new String[] { Manifest.permission.READ_EXTERNAL_STORAGE }, 7301);
            }
            r.put("granted", false);
            r.put("opened", true);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("nao consegui abrir a tela de permissao: " + e.getMessage());
        }
    }

    private Set<String> roots() {
        Set<String> out = new LinkedHashSet<>();
        File main = Environment.getExternalStorageDirectory();
        if (main != null) out.add(main.getAbsolutePath());
        try {
            for (File f : getContext().getExternalFilesDirs(null)) {
                if (f == null) continue;
                String p = f.getAbsolutePath();
                int k = p.indexOf("/Android/data/");
                if (k > 0) out.add(p.substring(0, k));
            }
        } catch (Exception e) {
            // ignora
        }
        return out;
    }

    private static String ext(String n) {
        int d = n.lastIndexOf('.');
        return d < 0 ? "" : n.substring(d + 1).toLowerCase(Locale.ROOT);
    }

    private static String baseName(String n) {
        int d = n.lastIndexOf('.');
        return (d <= 0 ? n : n.substring(0, d)).toLowerCase(Locale.ROOT);
    }

    /** guarda o resultado da varredura e as travas de tamanho/tempo */
    private static class Scan {
        final List<JSObject> vids = new ArrayList<>();
        final List<JSObject> subs = new ArrayList<>();
        final List<JSObject> auds = new ArrayList<>();
        final Set<String> vidBases = new HashSet<>();
        boolean truncated = false;
        long deadline;
    }

    private void walk(File dir, String root, String label, int depth, Scan sc) {
        if (depth > 12 || sc.truncated) return;
        if (System.currentTimeMillis() > sc.deadline) {
            sc.truncated = true;
            return;
        }
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (sc.truncated) return;
            String n = f.getName();
            if (n.startsWith(".")) continue;
            if (f.isDirectory()) {
                if (depth == 0 && (n.equals("Android") || n.equals("LOST.DIR"))) continue;
                walk(f, root, label, depth + 1, sc);
                continue;
            }
            String e = ext(n);
            String k = VID.contains(e) ? "v" : SUB.contains(e) ? "s" : AUD.contains(e) ? "a" : null;
            if (k == null) continue;
            long len = f.length();
            if (k.equals("a") && len < 200 * 1024) continue; // toques e sons curtos
            if (k.equals("v") && e.equals("ts") && len < 20L * 1024 * 1024) continue; // .ts de programacao nao e video
            if (k.equals("s") && len > 8L * 1024 * 1024) continue;
            if (k.equals("v") && sc.vids.size() >= MAX_VID) { sc.truncated = true; return; }
            if (k.equals("s") && sc.subs.size() >= MAX_SUB) { sc.truncated = true; return; }
            if (k.equals("a") && sc.auds.size() >= MAX_AUD) continue;
            JSObject o = new JSObject();
            String p = f.getAbsolutePath();
            String rel = p.startsWith(root + "/") ? p.substring(root.length() + 1) : n;
            o.put("p", p);
            o.put("n", n);
            o.put("s", len);
            o.put("m", f.lastModified());
            o.put("k", k);
            o.put("r", label == null ? rel : label + "/" + rel);
            if (k.equals("v")) {
                sc.vids.add(o);
                sc.vidBases.add(baseName(n));
            } else if (k.equals("s")) {
                sc.subs.add(o);
            } else {
                o.put("b", baseName(n));
                sc.auds.add(o);
            }
        }
    }

    /** lista videos, legendas e os audios que tem o mesmo nome de um video, no aparelho e no cartao SD */
    @PluginMethod
    public void scan(final PluginCall call) {
        if (!hasAccess()) {
            call.reject("sem permissao");
            return;
        }
        new Thread(() -> {
            try {
                Scan sc = new Scan();
                sc.deadline = System.currentTimeMillis() + MAX_MS;
                String main = Environment.getExternalStorageDirectory().getAbsolutePath();
                int sd = 0;
                for (String r : roots()) {
                    String label = null;
                    if (!r.equals(main)) {
                        sd++;
                        label = sd == 1 ? "Cartão SD" : "Cartão SD " + sd;
                    }
                    walk(new File(r), r, label, 0, sc);
                }
                JSArray out = new JSArray();
                for (JSObject o : sc.vids) out.put(o);
                for (JSObject o : sc.subs) out.put(o);
                for (JSObject o : sc.auds) {
                    if (sc.vidBases.contains(o.getString("b"))) {
                        o.remove("b");
                        out.put(o);
                    }
                }
                JSObject res = new JSObject();
                res.put("files", out);
                res.put("truncated", sc.truncated);
                call.resolve(res);
            } catch (Throwable e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        }).start();
    }

    /** endereco content:// do arquivo na galeria do Android (o reprodutor do WebView abre igual a um arquivo escolhido) */
    @PluginMethod
    public void contentUri(final PluginCall call) {
        final String path = call.getString("path");
        new Thread(() -> {
            JSObject r = new JSObject();
            Cursor c = null;
            try {
                Uri base = MediaStore.Files.getContentUri("external");
                c = getContext().getContentResolver().query(base, new String[] { MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE }, MediaStore.Files.FileColumns.DATA + "=?", new String[] { path }, null);
                if (c != null && c.moveToFirst()) {
                    long id = c.getLong(0);
                    int mt = c.getInt(1);
                    Uri u = mt == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ? ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                        : mt == MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO ? ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                        : ContentUris.withAppendedId(base, id);
                    r.put("uri", u.toString());
                }
            } catch (Exception e) {
                r.put("error", String.valueOf(e.getMessage()));
            } finally {
                if (c != null) c.close();
            }
            call.resolve(r);
        }).start();
    }

    /** le um pedaco de um arquivo (base64), para quando o endereco local nao aceitar leitura por partes */
    @PluginMethod
    public void read(final PluginCall call) {
        final String path = call.getString("path");
        final long off = (long) Math.floor(call.getDouble("off", 0.0));
        final int len = call.getInt("len", 0);
        final String wantDoc = call.getString("docId");
        new Thread(() -> {
            RandomAccessFile f = null;
            try {
                if (path == null || len <= 0 || len > 16 * 1024 * 1024) throw new Exception("pedido invalido");
                f = new RandomAccessFile(path, "r");
                f.seek(off);
                byte[] b = new byte[len];
                int o = 0;
                while (o < len) {
                    int n = f.read(b, o, len - o);
                    if (n < 0) break;
                    o += n;
                }
                JSObject r = new JSObject();
                r.put("data", Base64.encodeToString(b, 0, o, Base64.NO_WRAP));
                call.resolve(r);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            } finally {
                try {
                    if (f != null) f.close();
                } catch (Exception e) {
                    // ignora
                }
            }
        }).start();
    }

    /**
     * Legendas de texto de dentro de um MKV: o Android anda pelos blocos do arquivo e devolve so as falas
     * (antes o app puxava o arquivo inteiro pelo WebView, o que demorava muito).
     * start = onde comeca o primeiro Cluster, end = fim do Segment, tracks = numeros das faixas de legenda.
     */
    @PluginMethod
    public void mkvSubs(final PluginCall call) {
        final String path = call.getString("path");
        final long start = (long) Math.floor(call.getDouble("start", 0.0));
        final long end = (long) Math.floor(call.getDouble("end", 0.0));
        final JSArray ta = call.getArray("tracks");
        new Thread(() -> {
            try {
                if (path == null || ta == null || ta.length() == 0 || ta.length() > 64 || start <= 0) throw new Exception("pedido invalido");
                int[] tr = new int[ta.length()];
                for (int i = 0; i < tr.length; i++) tr[i] = ta.getInt(i);
                String json = MkvScan.scan(path, start, end, tr, 24L * 1024 * 1024);
                call.resolve(new JSObject(json));
            } catch (Throwable e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        }).start();
    }

    /** varios trechos pequenos de um arquivo de uma vez (falas de legenda de MP4, espalhadas pelo arquivo) */
    @PluginMethod
    public void readMany(final PluginCall call) {
        final String path = call.getString("path");
        final JSArray rs = call.getArray("ranges");
        new Thread(() -> {
            RandomAccessFile f = null;
            try {
                if (path == null || rs == null || rs.length() == 0 || rs.length() > 6000) throw new Exception("pedido invalido");
                f = new RandomAccessFile(path, "r");
                long size = f.length();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                JSArray lens = new JSArray();
                for (int i = 0; i < rs.length(); i++) {
                    JSONArray r = rs.getJSONArray(i);
                    long off = r.getLong(0);
                    int len = r.getInt(1);
                    if (off < 0 || len < 0 || len > (1 << 20) || bo.size() + (long) len > 24L * 1024 * 1024) throw new Exception("pedido invalido");
                    byte[] b = new byte[len];
                    int got = 0;
                    if (off < size) {
                        f.seek(off);
                        while (got < len) {
                            int n = f.read(b, got, len - got);
                            if (n < 0) break;
                            got += n;
                        }
                    }
                    bo.write(b, 0, got);
                    lens.put(got);
                }
                JSObject res = new JSObject();
                res.put("data", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                res.put("lens", lens);
                call.resolve(res);
            } catch (Throwable e) {
                call.reject(String.valueOf(e.getMessage()));
            } finally {
                try {
                    if (f != null) f.close();
                } catch (Exception e) {
                    // ignora
                }
            }
        }).start();
    }

    private static int toInt(String s) {
        try {
            return s == null ? 0 : Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /** miniatura (JPEG pequeno em base64) e duracao do video, feitas pelo Android sem abrir o reprodutor do WebView */
    @PluginMethod
    public void thumb(final PluginCall call) {
        final String path = call.getString("path");
        final int w = Math.max(60, Math.min(480, call.getInt("w", 180)));
        THUMBS.execute(() -> {
            JSObject r = new JSObject();
            MediaMetadataRetriever m = new MediaMetadataRetriever();
            try {
                if (path == null) throw new Exception("sem caminho");
                m.setDataSource(path);
                long dur = toInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                r.put("dur", dur / 1000.0);
                long atMs = Math.max(1000L, Math.min(95000L, (long) (dur * 0.22)));
                int vw = toInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                int vh = toInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                int h = vw > 0 && vh > 0 ? Math.max(2, Math.round(w * (float) vh / vw)) : w * 9 / 16;
                Bitmap bm = null;
                if (Build.VERSION.SDK_INT >= 27) bm = m.getScaledFrameAtTime(atMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h);
                if (bm == null) bm = m.getFrameAtTime(atMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (bm == null) bm = m.getFrameAtTime();
                if (bm != null) {
                    Bitmap sm = bm;
                    if (bm.getWidth() != w) {
                        int hh = Math.max(2, Math.round(w * (float) bm.getHeight() / bm.getWidth()));
                        sm = Bitmap.createScaledBitmap(bm, w, hh, true);
                    }
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    sm.compress(Bitmap.CompressFormat.JPEG, 60, bo);
                    r.put("img", "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                    if (sm != bm) sm.recycle();
                    bm.recycle();
                }
            } catch (Throwable e) {
                r.put("error", String.valueOf(e.getMessage()));
            } finally {
                try {
                    m.release();
                } catch (Throwable e) {
                    // ignora
                }
            }
            call.resolve(r);
        });
    }

    /* ================= pasta escolhida uma vez (Drive ou local, via SAF) =================
       O app guarda a permissao persistente da pasta e le/escreve arquivos pelo nome,
       sem login e sem duplicar: se ja existe arquivo com o nome, ele e truncado e reescrito. */

    private static final ExecutorService SAF = Executors.newFixedThreadPool(24);

    /* cache da listagem da pasta: com ~10 mil midias, listar tudo a cada escrita
       era o maior gargalo. Escrita/leitura usam o cache; safList forca atualizar. */
    private static final java.util.concurrent.ConcurrentHashMap<String, Map<String, JSObject>> SAF_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> SAF_CACHE_AT =
        new java.util.concurrent.ConcurrentHashMap<>();
    /* cancelar a enumeracao/sincronizacao pelo botao na tela */
    private static volatile boolean SAF_CANCEL = false;
    /* consultas ao provider rodam aqui para poder estourar tempo limite:
       consulta travada no Drive nao pode travar a sincronizacao para sempre */
    private static final ExecutorService SAF_Q = Executors.newCachedThreadPool();

    private Map<String, JSObject> safChildrenCached(Uri tree, boolean force) throws Exception {
        String key = tree.toString();
        Map<String, JSObject> hit = SAF_CACHE.get(key);
        if (hit != null && !force) return hit;
        Map<String, JSObject> fresh = safChildren(tree, null, false);
        SAF_CACHE.put(key, fresh);
        SAF_CACHE_AT.put(key, System.currentTimeMillis());
        return fresh;
    }

    private String safDocName(Uri tree, String docId) {
        Cursor c = null;
        try {
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            c = getContext().getContentResolver().query(doc,
                new String[] { DocumentsContract.Document.COLUMN_DISPLAY_NAME }, null, null, null);
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception e) {
            // ignora
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    private static volatile boolean SAF_LAST_LOADING = false;
    private static volatile boolean SAF_LAST_PARTIAL = false;
    private static volatile int SAF_LAST_QUERIES = 0;
    private static volatile String SAF_LAST_ENUM = "";
    private static volatile boolean SAF_LAST_TIMEDOUT = false;
    private static volatile boolean SAF_LAST_CANCELLED = false;
    private static volatile long SAF_LAST_ELAPSED = 0;

    /* estado de uma enumeracao da pasta: junta varias consultas (paginas,
       ordenacoes, particoes por prefixo) sem contar o mesmo documento duas
       vezes; duplicado de verdade = mesmo nome normalizado, outro docId,
       e vale o mais recente. */
    private class SafEnum {
        final Map<String, JSObject> out = new java.util.concurrent.ConcurrentHashMap<>();
        final Set<String> docIds = java.util.Collections.synchronizedSet(new HashSet<String>());
        int dup = 0, queries = 0;
        boolean loading = false, partial = false, timedOut = false, cancelled = false;
        String how = "";
        final long t0 = System.currentTimeMillis();
        /* teto total da enumeracao: passou disso, segue com o que enumerou */
        final long deadline = t0 + 150000;
        long lastNotify = 0;
        boolean expired() {
            if (SAF_CANCEL) { cancelled = true; return true; }
            if (System.currentTimeMillis() > deadline) { timedOut = true; return true; }
            return false;
        }
        void progress(String stage) {
            long now = System.currentTimeMillis();
            if (now - lastNotify < 700) return;
            lastNotify = now;
            try {
                JSObject r = new JSObject();
                r.put("stage", stage);
                r.put("seen", docIds.size());
                r.put("queries", queries);
                r.put("secs", (now - t0) / 1000);
                notifyListeners("safProgress", r);
            } catch (Exception e) { /* progresso e so exibicao */ }
        }
        synchronized int merge(List<JSObject> rows) {
            int added = 0;
            for (JSObject o : rows) {
                String id = o.optString("docId", "");
                String name = o.optString("name", "");
                if (id.isEmpty() || name.isEmpty()) continue;
                if (!docIds.add(id)) continue; /* mesmo documento de novo: nao e duplicado */
                added++;
                String key = safNameKey(name);
                JSObject old = out.get(key);
                if (old == null) out.put(key, o);
                else {
                    dup++;
                    if (o.optLong("modified", 0) >= old.optLong("modified", 0)) out.put(key, o);
                }
            }
            if (added > 0) progress("enumerando");
            return added;
        }
    }

    private List<JSObject> safQueryRows(final Uri uri, final Bundle b, final SafEnum st) throws Exception {
        /* tempo limite por consulta (30s, ou o que resta do teto total):
           consulta lenta e abandonada e a enumeracao segue parcial */
        long remain = st.deadline - System.currentTimeMillis();
        if (remain <= 0) { st.expired(); throw new Exception("enumeracao estourou o tempo limite"); }
        java.util.concurrent.Future<List<JSObject>> fut = SAF_Q.submit(
            new java.util.concurrent.Callable<List<JSObject>>() {
                public List<JSObject> call() throws Exception { return safQueryRowsRaw(uri, b, st); }
            });
        try {
            return fut.get(Math.min(30000, remain), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            fut.cancel(true);
            st.timedOut = true;
            throw new Exception("consulta ao Drive demorou demais e foi abandonada");
        }
    }

    private List<JSObject> safQueryRowsRaw(Uri uri, Bundle b, SafEnum st) throws Exception {
        String[] proj = new String[] {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED };
        st.queries++;
        Cursor c = b == null
            ? getContext().getContentResolver().query(uri, proj, null, null, null)
            : getContext().getContentResolver().query(uri, proj, b, null);
        if (c == null) throw new Exception("nao consegui listar a pasta escolhida");
        List<JSObject> rows = new ArrayList<>();
        try {
            try {
                Bundle ex = c.getExtras();
                if (ex != null && ex.getBoolean(DocumentsContract.EXTRA_LOADING, false)) st.loading = true;
            } catch (Exception e) { /* sem extras */ }
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                if (id == null || name == null) continue;
                JSObject o = new JSObject();
                o.put("name", name);
                o.put("docId", id);
                o.put("mime", c.isNull(2) ? "" : c.getString(2));
                o.put("size", c.isNull(3) ? -1L : c.getLong(3));
                o.put("modified", c.isNull(4) ? 0L : c.getLong(4));
                rows.add(o);
            }
        } finally {
            c.close();
        }
        return rows;
    }

    /* paginacao com ordenacao estavel: sem sort, o provider do Drive ignora
       o offset e devolve sempre os mesmos ~992 (teto por consulta).
       Devolve true se chegou numa pagina curta (enumerou tudo nessa ordem);
       false se a pagina repetiu (offset ignorado). */
    private boolean safPaged(Uri children, String sortCol, int direction, SafEnum st) {
        final int PAGE = 500;
        for (int page = 0; page < 60; page++) {
            if (st.expired()) return false;
            List<JSObject> rows;
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    Bundle b = new Bundle();
                    b.putInt(ContentResolver.QUERY_ARG_LIMIT, PAGE);
                    b.putInt(ContentResolver.QUERY_ARG_OFFSET, page * PAGE);
                    b.putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, new String[] { sortCol });
                    b.putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, direction);
                    rows = safQueryRows(children, b, st);
                } else {
                    if (page > 0) return false;
                    rows = safQueryRows(children, null, st);
                }
            } catch (Exception e) {
                if (page > 0) return false;
                try { rows = safQueryRows(children, null, st); }
                catch (Exception e2) { return false; }
                st.merge(rows);
                return rows.size() < 900;
            }
            int added = st.merge(rows);
            if (rows.size() < PAGE) return true;      /* pagina curta = ultima */
            if (added == 0) return false;             /* offset ignorado: repetiu */
        }
        return false;
    }

    private static String safLikeEscape(String prefix) {
        return prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /* consulta por prefixo de nome (LIKE). Devolve null se o provider nao
       honra a selecao (nomes fora do prefixo) ou recusa a consulta. */
    private List<JSObject> safQueryPrefix(Uri children, String prefix, SafEnum st) {
        String[][] attempts = new String[][] {
            { DocumentsContract.Document.COLUMN_DISPLAY_NAME + " LIKE ? ESCAPE '\\'",
              safLikeEscape(prefix) + "%" },
            { DocumentsContract.Document.COLUMN_DISPLAY_NAME + " LIKE ?",
              safLikeEscape(prefix) + "%" }
        };
        for (int ai = 0; ai < attempts.length; ai++) {
            String[] at = attempts[ai];
            try {
                Bundle b = new Bundle();
                b.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, at[0]);
                b.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] { at[1] });
                List<JSObject> rows = safQueryRows(children, b, st);
                int bad = 0;
                for (JSObject o : rows) {
                    String n = o.optString("name", "");
                    if (n.length() < prefix.length()
                        || !n.regionMatches(true, 0, prefix, 0, prefix.length())) bad++;
                }
                if (bad > Math.max(5, rows.size() / 20)) continue; /* selecao ignorada */
                /* sem ESCAPE, prefixo com %/_ escapado nao casa nada: vazio
                   dessa forma nao prova folha vazia, e selecao nao honrada */
                if (ai > 0 && rows.isEmpty() && (prefix.indexOf('%') >= 0 || prefix.indexOf('_') >= 0))
                    return null;
                return rows;
            } catch (Exception e) { /* tenta a proxima forma */ }
        }
        return null;
    }

    /* caracteres candidatos para subdividir um prefixo que bateu no teto:
       os observados na amostra + o alfabeto do nome codificado
       (encodeURIComponent: %XX hex, letras, digitos, . _ - ~). */
    private static java.util.LinkedHashSet<Character> safNextChars(String prefix, List<JSObject> rows) {
        java.util.LinkedHashSet<Character> cand = new java.util.LinkedHashSet<>();
        for (JSObject o : rows) {
            String n = o.optString("name", "");
            if (n.length() > prefix.length()) cand.add(n.charAt(prefix.length()));
        }
        String suffix = prefix.length() > 15 ? prefix.substring(15) : "";
        boolean incompletePct = suffix.endsWith("%")
            || (suffix.length() >= 2 && suffix.charAt(suffix.length() - 2) == '%');
        if (incompletePct) {
            for (char c : "0123456789ABCDEFabcdef".toCharArray()) cand.add(c);
        } else {
            for (char c : "%._-~0123456789".toCharArray()) cand.add(c);
            if (suffix.isEmpty()) {
                for (char c = 'a'; c <= 'z'; c++) cand.add(c);
                for (char c = 'A'; c <= 'Z'; c++) cand.add(c);
            }
        }
        return cand;
    }

    /* enumeracao das midias por particao de prefixo: cada consulta LIKE
       devolve no maximo o teto do provider (~992); prefixo que bate no teto
       subdivide pelo proximo caractere ate cada folha caber numa consulta.
       Consultas em paralelo (8) porque sao centenas em pasta de 10 mil. */
    private boolean safPartitionMedia(final Uri children, final SafEnum st) {
        final int CAP = 900, BUDGET = 1400;
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        queue.add("minerador-media-");
        ExecutorService pool = Executors.newFixedThreadPool(16);
        boolean complete = true;
        try {
            while (!queue.isEmpty()) {
                if (st.queries > BUDGET || st.expired()) { complete = false; break; }
                st.progress("enumerando");
                final List<String> batch = new ArrayList<>();
                while (!queue.isEmpty() && batch.size() < 48) batch.add(queue.poll());
                List<java.util.concurrent.Future<List<JSObject>>> futs = new ArrayList<>();
                for (final String prefix : batch) {
                    futs.add(pool.submit(new java.util.concurrent.Callable<List<JSObject>>() {
                        public List<JSObject> call() { return safQueryPrefix(children, prefix, st); }
                    }));
                }
                for (int i = 0; i < batch.size(); i++) {
                    String prefix = batch.get(i);
                    List<JSObject> rows = null;
                    try {
                        long remain = st.deadline - System.currentTimeMillis();
                        rows = futs.get(i).get(Math.max(1000, Math.min(35000, remain)),
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (Exception e) { rows = null; if (st.expired()) complete = false; }
                    if (rows == null) { complete = false; continue; }
                    st.merge(rows);
                    if (rows.size() >= CAP) {
                        if (prefix.length() >= 64) { complete = false; continue; }
                        for (char c : safNextChars(prefix, rows)) queue.add(prefix + c);
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return complete;
    }

    /** lista os filhos da pasta: nome normalizado -> documento mais recente.
        Pasta de 10 mil arquivos: o provider do Drive corta cada consulta em
        ~992. Enumeracao em camadas: (1) paginacao ordenada por nome;
        (2) outras ordenacoes (nome desc, modificado asc/desc) pegando as
        outras pontas; (3) particao das midias por prefixo de nome (LIKE),
        subdividindo ate cada folha caber no teto. SAF_LAST_PARTIAL diz se
        mesmo assim pode ter ficado arquivo fora. */
    private Map<String, JSObject> safChildren(Uri tree, int[] dupCount, boolean light) throws Exception {
        String treeDoc = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc);
        SafEnum st = new SafEnum();
        boolean complete;
        if (light) {
            /* modo leve: so a primeira pagina ordenada por nome (backup, meta,
               eventos e indice vem antes das midias). Usado quando indice +
               registro local ja resolvem as midias: enumerar 10 mil arquivos
               a cada sincronizacao era o que parecia travamento. */
            try {
                Bundle b = new Bundle();
                if (Build.VERSION.SDK_INT >= 26) {
                    b.putInt(ContentResolver.QUERY_ARG_LIMIT, 500);
                    b.putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS,
                        new String[] { DocumentsContract.Document.COLUMN_DISPLAY_NAME });
                    b.putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION,
                        ContentResolver.QUERY_SORT_DIRECTION_ASCENDING);
                }
                st.merge(safQueryRows(children, Build.VERSION.SDK_INT >= 26 ? b : null, st));
            } catch (Exception e) { /* segue parcial */ }
            complete = false;
            st.how = "leve (indice+registro)";
        } else {
            complete = safPaged(children,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ContentResolver.QUERY_SORT_DIRECTION_ASCENDING, st);
            st.how = "paginas por nome";
        }
        if (!complete && st.docIds.size() >= 900) {
            safPaged(children, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ContentResolver.QUERY_SORT_DIRECTION_DESCENDING, st);
            safPaged(children, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                ContentResolver.QUERY_SORT_DIRECTION_ASCENDING, st);
            safPaged(children, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                ContentResolver.QUERY_SORT_DIRECTION_DESCENDING, st);
            st.how = "paginas+ordenacoes";
            boolean part = false;
            if (Build.VERSION.SDK_INT >= 26) part = safPartitionMedia(children, st);
            if (part) { complete = true; st.how = "particao por prefixo"; }
        }
        st.partial = !complete;
        SAF_LAST_LOADING = st.loading;
        SAF_LAST_PARTIAL = st.partial;
        SAF_LAST_QUERIES = st.queries;
        SAF_LAST_ENUM = st.how;
        SAF_LAST_TIMEDOUT = st.timedOut;
        SAF_LAST_CANCELLED = st.cancelled;
        SAF_LAST_ELAPSED = System.currentTimeMillis() - st.t0;
        st.lastNotify = 0;
        st.progress("enumerado");
        if (dupCount != null) dupCount[0] = st.dup;
        if (st.out.isEmpty() && st.queries == 0)
            throw new Exception("nao consegui listar a pasta escolhida");
        return st.out;
    }

    /** nome normalizado p/ comparar: %XX decodificado + NFC (o Drive pode
        listar o nome decodificado enquanto gravamos codificado) */
    private static String safNameKey(String name) {
        if (name == null) return "";
        String t = name;
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (c == '%' && i + 2 < t.length()) {
                    int v = Integer.parseInt(t.substring(i + 1, i + 3), 16);
                    bo.write(v); i += 2;
                } else {
                    byte[] bb = String.valueOf(c).getBytes("UTF-8");
                    bo.write(bb, 0, bb.length);
                }
            }
            t = new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) { /* mantem o nome como veio */ }
        try { t = java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFC); }
        catch (Exception e) { /* sem normalizacao */ }
        return t;
    }

    private JSObject safCacheFind(Uri tree, String name) {
        /* so o cache: procurar um nome nao pode disparar a enumeracao
           inteira da pasta (10 mil arquivos) */
        Map<String, JSObject> cache = SAF_CACHE.get(tree.toString());
        if (cache == null) return null;
        JSObject doc = cache.get(name);
        if (doc != null) return doc;
        String key = safNameKey(name);
        JSObject best = null;
        for (JSObject o : cache.values()) {
            if (key.equals(safNameKey(o.optString("name", "")))) {
                if (best == null || o.optLong("modified", 0) >= best.optLong("modified", 0)) best = o;
            }
        }
        return best;
    }

    private JSObject safCursorFind(Uri tree, Cursor c, String name) {
        if (c == null) return null;
        String key = safNameKey(name);
        JSObject best = null;
        try {
            while (c.moveToNext()) {
                String id = c.getString(0);
                String nm = c.getString(1);
                if (id == null || nm == null) continue;
                if (!key.equals(safNameKey(nm))) continue;
                JSObject o = new JSObject();
                o.put("name", nm);
                o.put("docId", id);
                o.put("mime", c.getColumnCount() > 2 && !c.isNull(2) ? c.getString(2) : "");
                o.put("size", c.getColumnCount() > 3 && !c.isNull(3) ? c.getLong(3) : -1L);
                o.put("modified", c.getColumnCount() > 4 && !c.isNull(4) ? c.getLong(4) : 0L);
                if (best == null || o.optLong("modified", 0) >= best.optLong("modified", 0)) best = o;
            }
        } catch (Exception e) { /* provider recusou: sem resultado */ }
        finally { try { c.close(); } catch (Exception e) {} }
        if (best != null) {
            try { safChildrenCached(tree, false).put(safNameKey(best.optString("name", name)), best); }
            catch (Exception e) { /* cache e so otimizacao */ }
        }
        return best;
    }

    /** acha um arquivo pelo nome mesmo fora da listagem parcial (~955 de
        ~10.600): cache normalizado -> consulta com selecao por nome ->
        busca do provider (search documents). Sem isso, ler fora da listagem
        falhava "nao encontrado" e escrever criava DUPLICADO com o mesmo
        nome (createDocument nao trunca o existente: cria outro). */
    private JSObject safFindDoc(Uri tree, String name) {
        JSObject doc = safCacheFind(tree, name);
        if (doc != null) return doc;
        if (Build.VERSION.SDK_INT < 26) return null;
        String[] proj = new String[] {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED };
        String decoded = safNameKey(name);
        String[] variants = decoded.equals(name) ? new String[] { name }
            : new String[] { name, decoded };
        String treeDoc = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc);
        for (String v : variants) {
            try {
                Bundle b = new Bundle();
                b.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME + " = ?");
                b.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] { v });
                doc = safCursorFind(tree,
                    getContext().getContentResolver().query(children, proj, b, null), name);
                if (doc != null) return doc;
            } catch (Exception e) { /* provider sem selecao: tenta busca */ }
        }
        for (String v : variants) {
            try {
                Bundle b = new Bundle();
                b.putString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, v);
                doc = safCursorFind(tree,
                    getContext().getContentResolver().query(children, proj, b, null), name);
                if (doc != null) return doc;
            } catch (Exception e) { /* provider sem query por nome */ }
        }
        return null;
    }

    private Uri safDocUri(Uri tree, String docId) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, docId);
    }

    /** abre o seletor de pasta do Android (Drive, Downloads, cartao...) */
    @PluginMethod
    public void safPickFolder(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            startActivityForResult(call, i, "safPicked");
        } catch (Exception e) {
            call.reject("nao consegui abrir o seletor de pasta: " + e.getMessage());
        }
    }

    @ActivityCallback
    private void safPicked(PluginCall call, ActivityResult res) {
        if (call == null) return;
        Intent d = res.getData();
        if (res.getResultCode() != Activity.RESULT_OK || d == null || d.getData() == null) {
            call.reject("nenhuma pasta escolhida");
            return;
        }
        Uri u = d.getData();
        try {
            int flags = d.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            getContext().getContentResolver().takePersistableUriPermission(u, flags);
        } catch (Exception e) {
            call.reject("o Android nao deixou guardar a permissao dessa pasta: " + e.getMessage());
            return;
        }
        JSObject r = new JSObject();
        r.put("uri", u.toString());
        String name = null;
        try {
            name = safDocName(u, DocumentsContract.getTreeDocumentId(u));
        } catch (Exception e) {
            // ignora
        }
        r.put("name", name == null ? "Pasta escolhida" : name);
        r.put("provider", u.getAuthority() == null ? "" : u.getAuthority());
        call.resolve(r);
    }

    /** a pasta continua acessivel (permissao guardada e listavel)? */
    @PluginMethod
    public void safStatus(final PluginCall call) {
        final String s = call.getString("uri");
        SAF.execute(() -> {
            JSObject r = new JSObject();
            try {
                if (s == null) throw new Exception("sem pasta");
                Uri tree = Uri.parse(s);
                boolean perm = false;
                for (android.content.UriPermission p : getContext().getContentResolver().getPersistedUriPermissions()) {
                    if (p.getUri().equals(tree) && p.isReadPermission() && p.isWritePermission()) perm = true;
                }
                /* status nao enumera a pasta: enumerar 10 mil arquivos so
                   para conferir a permissao parecia travamento */
                r.put("ok", true);
                r.put("persisted", perm);
                r.put("files", -1);
                String name = safDocName(tree, DocumentsContract.getTreeDocumentId(tree));
                r.put("name", name == null ? "" : name);
            } catch (Exception e) {
                r.put("ok", false);
                r.put("error", String.valueOf(e.getMessage()));
            }
            call.resolve(r);
        });
    }

    @PluginMethod
    public void safCancel(final PluginCall call) {
        SAF_CANCEL = true;
        call.resolve(new JSObject());
    }

    @PluginMethod
    public void safList(final PluginCall call) {
        final String s = call.getString("uri");
        final boolean light = Boolean.TRUE.equals(call.getBoolean("light", false));
        final int maxAgeSec = call.getInt("maxAgeSec", 0);
        SAF.execute(() -> {
            try {
                if (s == null) throw new Exception("sem pasta escolhida");
                SAF_CANCEL = false;
                int[] dup = new int[1];
                Map<String, JSObject> kids;
                Long cachedAt = SAF_CACHE_AT.get(s);
                if (!light && maxAgeSec > 0 && cachedAt != null
                        && System.currentTimeMillis() - cachedAt < maxAgeSec * 1000L
                        && SAF_CACHE.get(s) != null) {
                    kids = SAF_CACHE.get(s);
                    SAF_LAST_ENUM = "cache da enumeracao anterior";
                    SAF_LAST_PARTIAL = false;
                    SAF_LAST_TIMEDOUT = false;
                    SAF_LAST_CANCELLED = false;
                    SAF_LAST_ELAPSED = 0;
                } else {
                    kids = safChildren(Uri.parse(s), dup, light);
                    if (!light) {
                        SAF_CACHE.put(s, kids);
                        SAF_CACHE_AT.put(s, System.currentTimeMillis());
                    }
                }
                JSArray out = new JSArray();
                for (JSObject o : kids.values()) out.put(o);
                JSObject r = new JSObject();
                r.put("files", out);
                r.put("duplicates", dup[0]);
                r.put("loading", SAF_LAST_LOADING);
                r.put("partial", SAF_LAST_PARTIAL);
                r.put("queries", SAF_LAST_QUERIES);
                r.put("enum", SAF_LAST_ENUM);
                r.put("timedOut", SAF_LAST_TIMEDOUT);
                r.put("cancelled", SAF_LAST_CANCELLED);
                r.put("elapsedMs", SAF_LAST_ELAPSED);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("nao consegui listar a pasta: " + e.getMessage());
            }
        });
    }

    /** lista TODAS as variantes (duplicados) de um nome na pasta, mais
        recente primeiro (desempate: maior). A enumeracao normal fica so com
        a mais recente; para indice/backup duplicado truncado, o JS precisa
        tentar as outras antes de desistir. */
    @PluginMethod
    public void safVariants(final PluginCall call) {
        final String s = call.getString("uri");
        final String name = call.getString("name");
        SAF.execute(() -> {
            try {
                if (s == null || name == null) throw new Exception("pedido invalido");
                Uri tree = Uri.parse(s);
                java.util.LinkedHashMap<String, JSObject> found = new java.util.LinkedHashMap<>();
                JSObject cached = safCacheFind(tree, name);
                if (cached != null) found.put(cached.optString("docId", ""), cached);
                if (Build.VERSION.SDK_INT >= 26) {
                    String[] proj = new String[] {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED };
                    String decoded = safNameKey(name);
                    String[] variants = decoded.equals(name) ? new String[] { name }
                        : new String[] { name, decoded };
                    String treeDoc = DocumentsContract.getTreeDocumentId(tree);
                    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc);
                    String key = safNameKey(name);
                    for (String v : variants) {
                        for (int mode = 0; mode < 2; mode++) {
                            try {
                                Bundle b = new Bundle();
                                if (mode == 0) {
                                    b.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                                        DocumentsContract.Document.COLUMN_DISPLAY_NAME + " = ?");
                                    b.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                                        new String[] { v });
                                } else {
                                    b.putString(DocumentsContract.QUERY_ARG_DISPLAY_NAME, v);
                                }
                                Cursor c = getContext().getContentResolver().query(children, proj, b, null);
                                if (c == null) continue;
                                try {
                                    while (c.moveToNext()) {
                                        String id = c.getString(0), nm = c.getString(1);
                                        if (id == null || nm == null) continue;
                                        if (!key.equals(safNameKey(nm))) continue;
                                        JSObject o = new JSObject();
                                        o.put("name", nm); o.put("docId", id);
                                        o.put("mime", c.getColumnCount() > 2 && !c.isNull(2) ? c.getString(2) : "");
                                        o.put("size", c.getColumnCount() > 3 && !c.isNull(3) ? c.getLong(3) : -1L);
                                        o.put("modified", c.getColumnCount() > 4 && !c.isNull(4) ? c.getLong(4) : 0L);
                                        found.put(id, o);
                                    }
                                } finally { c.close(); }
                            } catch (Exception e) { /* provider sem esse modo de consulta */ }
                        }
                    }
                }
                java.util.List<JSObject> docs = new ArrayList<>(found.values());
                java.util.Collections.sort(docs, (a, b2) -> {
                    long dm = b2.optLong("modified", 0) - a.optLong("modified", 0);
                    if (dm != 0) return dm > 0 ? 1 : -1;
                    long ds = b2.optLong("size", -1) - a.optLong("size", -1);
                    return ds > 0 ? 1 : (ds < 0 ? -1 : 0);
                });
                JSArray out = new JSArray();
                for (JSObject o : docs) out.put(o);
                JSObject r = new JSObject();
                r.put("docs", out);
                call.resolve(r);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    /** le um pedaco de um arquivo da pasta pelo nome (base64); devolve tambem tamanho e modificado */
    @PluginMethod
    public void safRead(final PluginCall call) {
        final String s = call.getString("uri");
        final String name = call.getString("name");
        final long off = (long) Math.floor(call.getDouble("off", 0.0));
        final int len = call.getInt("len", 0);
        final String wantDoc = call.getString("docId");
        SAF.execute(() -> {
            InputStream in = null;
            try {
                if (s == null || name == null || len <= 0 || len > 6 * 1024 * 1024) throw new Exception("pedido invalido");
                Uri tree = Uri.parse(s);
                JSObject doc = safFindDoc(tree, name);
                if (wantDoc != null && !wantDoc.isEmpty()) {
                    /* variante especifica entre duplicados com o mesmo nome */
                    JSObject v = new JSObject();
                    v.put("name", name); v.put("docId", wantDoc);
                    v.put("size", doc != null && wantDoc.equals(doc.optString("docId", ""))
                        ? doc.optLong("size", -1) : -1L);
                    v.put("modified", 0L);
                    doc = v;
                }
                if (doc == null) throw new Exception("arquivo nao encontrado na pasta: " + name);
                in = getContext().getContentResolver().openInputStream(safDocUri(tree, doc.getString("docId")));
                if (in == null) throw new Exception("nao consegui abrir " + name);
                long skip = off;
                while (skip > 0) {
                    long n = in.skip(skip);
                    if (n <= 0) {
                        if (in.read() < 0) break;
                        n = 1;
                    }
                    skip -= n;
                }
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int want = len;
                while (want > 0) {
                    int n = in.read(buf, 0, Math.min(buf.length, want));
                    if (n < 0) break;
                    bo.write(buf, 0, n);
                    want -= n;
                }
                JSObject r = new JSObject();
                r.put("data", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                r.put("size", doc.optLong("size", -1));
                r.put("modified", doc.optLong("modified", 0));
                call.resolve(r);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            } finally {
                try {
                    if (in != null) in.close();
                } catch (Exception e) {
                    // ignora
                }
            }
        });
    }

    /** le varios arquivos de uma vez (download em lote, como o upload):
        uma chamada da ponte para o lote, leitura em paralelo nas threads
        nativas, busca por nome fora da listagem parcial. Resultado por
        arquivo: erro num nao derruba os outros. */
    @PluginMethod
    public void safReadMany(final PluginCall call) {
        final String s = call.getString("uri");
        final JSArray files = call.getArray("files");
        if (s == null || files == null) { call.reject("pedido invalido"); return; }
        new Thread(() -> {
            try {
                Uri tree = Uri.parse(s);
                int n = files.length();
                JSObject[] results = new JSObject[n];
                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(n);
                for (int i = 0; i < n; i++) {
                    final int idx = i;
                    SAF.execute(() -> {
                        JSObject r = new JSObject();
                        long t0 = System.currentTimeMillis();
                        String name = "";
                        try {
                            name = files.getString(idx);
                            JSObject doc = safFindDoc(tree, name);
                            if (doc == null) throw new Exception("arquivo nao encontrado na pasta: " + name);
                            InputStream in = getContext().getContentResolver()
                                .openInputStream(safDocUri(tree, doc.getString("docId")));
                            if (in == null) throw new Exception("nao consegui abrir " + name);
                            ByteArrayOutputStream bo = new ByteArrayOutputStream();
                            byte[] buf = new byte[65536];
                            int rd;
                            try (InputStream ii = in) {
                                while ((rd = ii.read(buf)) > 0) {
                                    bo.write(buf, 0, rd);
                                    if (bo.size() > 20 * 1024 * 1024)
                                        throw new Exception(name + " e grande demais para o lote");
                                }
                            }
                            byte[] bytes = bo.toByteArray();
                            r.put("name", name); r.put("ok", true);
                            r.put("data", Base64.encodeToString(bytes, Base64.NO_WRAP));
                            r.put("size", (long) bytes.length);
                        } catch (Exception e) {
                            r.put("name", name); r.put("ok", false);
                            r.put("error", String.valueOf(e.getMessage()));
                        }
                        r.put("ms", System.currentTimeMillis() - t0);
                        results[idx] = r;
                        latch.countDown();
                    });
                }
                latch.await();
                JSArray out = new JSArray();
                for (JSObject r : results) out.put(r);
                JSObject res = new JSObject();
                res.put("results", out);
                call.resolve(res);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        }).start();
    }

    private static String safMime(String name) {
        String e = ext(name);
        if (e.equals("json")) return "application/json";
        if (e.equals("txt")) return "text/plain";
        if (e.equals("jpg") || e.equals("jpeg")) return "image/jpeg";
        if (e.equals("png")) return "image/png";
        if (e.equals("webp")) return "image/webp";
        if (e.equals("gif")) return "image/gif";
        if (e.equals("mp3")) return "audio/mpeg";
        if (e.equals("m4a")) return "audio/mp4";
        if (e.equals("ogg") || e.equals("opus")) return "audio/ogg";
        if (e.equals("wav")) return "audio/wav";
        if (e.equals("aac")) return "audio/aac";
        if (e.equals("flac")) return "audio/flac";
        return "application/octet-stream";
    }

    /** temporario local onde o arquivo e montado pedaco a pedaco antes de ir para a pasta */
    private File safTemp(String name) throws Exception {
        File dir = new File(getContext().getCacheDir(), "saf-tmp");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("sem espaco temporario no aparelho");
        return new File(dir, Integer.toHexString(name.hashCode()) + "-" + name.replaceAll("[^A-Za-z0-9._-]", "_"));
    }

    /**
     * Escreve um arquivo na pasta pelo nome (base64), em pedacos.
     * O provider do Google Drive nao aceita append ("wa") via SAF, entao os pedacos
     * sao montados num temporario local (append=false comeca do zero, append=true
     * continua o temporario) e, no pedaco final (final=true), o arquivo inteiro e
     * copiado para a pasta abrindo o destino UMA vez em "wt" (trunca o existente,
     * sem duplicar e sem deixar resto de uma tentativa parcial anterior).
     */
    @PluginMethod
    public void safWrite(final PluginCall call) {
        final String s = call.getString("uri");
        final String name = call.getString("name");
        final String data = call.getString("data");
        final boolean append = Boolean.TRUE.equals(call.getBoolean("append", false));
        final boolean fin = Boolean.TRUE.equals(call.getBoolean("final", false));
        SAF.execute(() -> {
            File tmp = null;
            try {
                if (s == null || name == null || data == null) throw new Exception("pedido invalido");
                if (name.contains("/") || name.contains("\\")) throw new Exception("nome de arquivo invalido");
                byte[] bytes = Base64.decode(data, Base64.DEFAULT);
                /* arquivo de um pedaco so (a maioria das midias): grava direto
                   no destino, sem temporario. Antes cada arquivo era escrito
                   num temporario local e depois copiado: o dobro de IO por
                   arquivo, em milhares de arquivos. */
                boolean direct = !append && fin;
                long total;
                if (direct) {
                    total = bytes.length;
                } else {
                    tmp = safTemp(name);
                    try (FileOutputStream fos = new FileOutputStream(tmp, append)) {
                        fos.write(bytes);
                    }
                    total = tmp.length();
                }
                if (!fin) {
                    JSObject r = new JSObject();
                    r.put("name", name);
                    r.put("written", bytes.length);
                    r.put("staged", total);
                    call.resolve(r);
                    return;
                }
                Uri tree = Uri.parse(s);
                ContentResolver cr = getContext().getContentResolver();
                /* Nao forcar listagem aqui: arquivo novo nao esta no cache e forcar
                   relistava a pasta inteira (~10 mil arquivos) a CADA upload,
                   serializando tudo. O cache vem da listagem do inicio da
                   sincronizacao e ganha cada arquivo criado. */
                /* procurar o existente ANTES de criar: o cache vem da listagem
                   parcial (~955 de ~10.600); arquivo fora dela nao estava no
                   cache e o createDocument criava um DUPLICADO com o mesmo
                   nome em vez de truncar (foram 1.008 duplicados). Existindo,
                   abre o documento em "wt" e reescreve; so cria se nao existir. */
                JSObject doc = safFindDoc(tree, name);
                Uri docUri;
                if (doc != null) {
                    docUri = safDocUri(tree, doc.getString("docId"));
                } else {
                    String treeDoc = DocumentsContract.getTreeDocumentId(tree);
                    docUri = DocumentsContract.createDocument(cr, safDocUri(tree, treeDoc), safMime(name), name);
                    if (docUri == null) throw new Exception("o Drive nao deixou criar " + name + " nessa pasta");
                    try {
                        JSObject no = new JSObject();
                        no.put("name", name);
                        no.put("docId", DocumentsContract.getDocumentId(docUri));
                        no.put("size", total);
                        no.put("modified", System.currentTimeMillis());
                        safChildrenCached(tree, false).put(safNameKey(name), no);
                    } catch (Exception e) { /* cache e so otimizacao */ }
                }
                OutputStream out;
                try {
                    out = cr.openOutputStream(docUri, "wt");
                } catch (Exception e) {
                    out = cr.openOutputStream(docUri, "w");
                }
                if (out == null) throw new Exception("nao consegui abrir " + name + " para escrever na pasta");
                if (direct) {
                    try (OutputStream o = out) {
                        o.write(bytes);
                        o.flush();
                    }
                } else {
                    try (InputStream in = new FileInputStream(tmp); OutputStream o = out) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                        o.flush();
                    }
                }
                JSObject r = new JSObject();
                r.put("name", name);
                r.put("written", total);
                call.resolve(r);
            } catch (Exception e) {
                String m = String.valueOf(e.getMessage());
                if (m == null || m.startsWith("Unsupported") || m.contains("mode:")) {
                    m = "a pasta nao aceitou gravar " + name + "; confira a conexao e o espaco no Drive e tente \"Enviar agora\" de novo";
                }
                call.reject(m);
            } finally {
                if (fin && tmp != null) {
                    try { tmp.delete(); } catch (Exception e) { /* ignora */ }
                }
            }
        });
    }


    /** grava um arquivo inteiro na pasta (cria ou trunca), devolvendo bytes gravados */
    private long safWriteOne(Uri tree, String name, byte[] bytes, boolean findFirst) throws Exception {
        ContentResolver cr = getContext().getContentResolver();
        /* idem safWrite: achar o existente antes de criar, senao cada reenvio
           vira duplicado. findFirst (reenvio de arquivo conhecido) busca no
           provider; midia nova so confere o cache, para nao pagar uma busca
           por arquivo na subida grande. */
        JSObject doc = findFirst ? safFindDoc(tree, name) : safCacheFind(tree, name);
        Uri docUri;
        if (doc != null) {
            docUri = safDocUri(tree, doc.getString("docId"));
        } else {
            String treeDoc = DocumentsContract.getTreeDocumentId(tree);
            docUri = DocumentsContract.createDocument(cr, safDocUri(tree, treeDoc), safMime(name), name);
            if (docUri == null) throw new Exception("o Drive nao deixou criar " + name + " nessa pasta");
            try {
                JSObject no = new JSObject();
                no.put("name", name);
                no.put("docId", DocumentsContract.getDocumentId(docUri));
                no.put("size", (long) bytes.length);
                no.put("modified", System.currentTimeMillis());
                safChildrenCached(tree, false).put(safNameKey(name), no);
            } catch (Exception e) { /* cache e so otimizacao */ }
        }
        OutputStream out;
        try { out = cr.openOutputStream(docUri, "wt"); }
        catch (Exception e) { out = cr.openOutputStream(docUri, "w"); }
        if (out == null) throw new Exception("nao consegui abrir " + name + " para escrever na pasta");
        try (OutputStream o = out) { o.write(bytes); o.flush(); }
        return bytes.length;
    }

    /**
     * Grava varios arquivos de uma vez: uma chamada da ponte JS->nativo para o
     * lote inteiro, escritos em paralelo nas threads nativas. Antes era uma
     * chamada de ponte por arquivo (~60/min mesmo com 12 em voo: o custo por
     * arquivo no caminho do app dominava). Resultado por arquivo: erro num
     * nao derruba os outros.
     */
    @PluginMethod
    public void safWriteMany(final PluginCall call) {
        final String s = call.getString("uri");
        final JSArray files = call.getArray("files");
        if (s == null || files == null) { call.reject("pedido invalido"); return; }
        /* coordenador fora do pool SAF: ele espera as tarefas do pool */
        new Thread(() -> {
            try {
                Uri tree = Uri.parse(s);
                int n = files.length();
                JSObject[] results = new JSObject[n];
                java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(n);
                for (int i = 0; i < n; i++) {
                    final int idx = i;
                    SAF.execute(() -> {
                        JSObject r = new JSObject();
                        long t0 = System.currentTimeMillis();
                        try {
                            org.json.JSONObject f = files.getJSONObject(idx);
                            String name = f.getString("name");
                            if (name.contains("/") || name.contains("\\")) throw new Exception("nome de arquivo invalido");
                            byte[] bytes = Base64.decode(f.getString("data"), Base64.DEFAULT);
                            long w = safWriteOne(tree, name, bytes, f.optBoolean("find", false));
                            r.put("name", name); r.put("ok", true); r.put("written", w);
                        } catch (Exception e) {
                            r.put("ok", false);
                            r.put("error", String.valueOf(e.getMessage()));
                            try { r.put("name", files.getJSONObject(idx).optString("name", "")); } catch (Exception e2) {}
                        }
                        r.put("ms", System.currentTimeMillis() - t0);
                        results[idx] = r;
                        latch.countDown();
                    });
                }
                latch.await();
                JSArray out = new JSArray();
                for (JSObject r : results) out.put(r);
                JSObject res = new JSObject();
                res.put("results", out);
                call.resolve(res);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        }).start();
    }

    /** apaga todos os documentos com esse nome na pasta (inclui duplicados) */
    @PluginMethod
    public void safDelete(final PluginCall call) {
        final String s = call.getString("uri");
        final String name = call.getString("name");
        SAF.execute(() -> {
            try {
                if (s == null || name == null) throw new Exception("pedido invalido");
                Uri tree = Uri.parse(s);
                String treeDoc = DocumentsContract.getTreeDocumentId(tree);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc);
                Cursor c = getContext().getContentResolver().query(children, new String[] {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME }, null, null, null);
                int deleted = 0;
                if (c != null) {
                    try {
                        while (c.moveToNext()) {
                            if (name.equals(c.getString(1))) {
                                try {
                                    if (DocumentsContract.deleteDocument(getContext().getContentResolver(), safDocUri(tree, c.getString(0)))) deleted++;
                                } catch (Exception e) {
                                    // tenta os outros
                                }
                            }
                        }
                    } finally {
                        c.close();
                    }
                }
                Map<String, JSObject> cached = SAF_CACHE.get(s);
                if (cached != null && deleted > 0) cached.remove(name);
                JSObject r = new JSObject();
                r.put("deleted", deleted);
                call.resolve(r);
            } catch (Exception e) {
                call.reject(String.valueOf(e.getMessage()));
            }
        });
    }

    /** tipo de conexao atual (wifi, dados moveis, nenhuma), para nao gastar banda com midia grande */
    @PluginMethod
    public void netInfo(PluginCall call) {
        JSObject r = new JSObject();
        String type = "none";
        try {
            ConnectivityManager cm = (ConnectivityManager) getContext().getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network n = cm.getActiveNetwork();
                NetworkCapabilities cap = n == null ? null : cm.getNetworkCapabilities(n);
                if (cap != null) {
                    if (cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) type = "wifi";
                    else if (cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) type = "cellular";
                    else if (cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) type = "ethernet";
                    else type = "other";
                }
            }
        } catch (Exception e) {
            type = "unknown";
        }
        r.put("type", type);
        call.resolve(r);
    }

    /**
     * HTTP para a sincronizacao com o AnkiWeb: o WebView nao pode falar com o
     * servidor (CORS e cabecalhos proprios), entao o Android faz a chamada.
     * Nao segue redirecionamento sozinho: trata 301/302/307/308 na mao,
     * preservando metodo, corpo e cabecalhos (o AnkiWeb usa 308 para mandar
     * para o servidor certo da conta). Corpo vai e volta em base64.
     * So aceita https em ankiweb.net ou subdominio dele.
     */
    @PluginMethod
    public void ankiHttp(final PluginCall call) {
        final String url0 = call.getString("url");
        final String method0 = call.getString("method");
        final String method = method0 == null ? "POST" : method0;
        final String body64 = call.getString("body");
        final JSObject headers = call.getObject("headers");
        new Thread(() -> {
            try {
                if (url0 == null) throw new Exception("sem endereco");
                byte[] body = body64 == null || body64.isEmpty()
                        ? new byte[0] : Base64.decode(body64, Base64.DEFAULT);
                String url = url0;
                for (int hop = 0; hop <= 5; hop++) {
                    URL u = new URL(url);
                    String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.US);
                    if (!"https".equals(u.getProtocol())
                            || !(host.equals("ankiweb.net") || host.endsWith(".ankiweb.net"))) {
                        throw new Exception("endereco nao permitido: " + host);
                    }
                    HttpURLConnection c = (HttpURLConnection) u.openConnection();
                    c.setInstanceFollowRedirects(false);
                    c.setConnectTimeout(30000);
                    c.setReadTimeout(120000);
                    c.setRequestMethod(method == null ? "POST" : method);
                    c.setDoInput(true);
                    if (headers != null) {
                        Iterator<String> keys = headers.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            String v = headers.optString(k, null);
                            if (v != null) c.setRequestProperty(k, v);
                        }
                    }
                    if (body.length > 0 || "POST".equals(method)) {
                        c.setDoOutput(true);
                        c.setFixedLengthStreamingMode(body.length);
                        try (OutputStream os = c.getOutputStream()) {
                            os.write(body);
                        }
                    }
                    int status = c.getResponseCode();
                    if ((status == 301 || status == 302 || status == 307 || status == 308) && hop < 5) {
                        String loc = c.getHeaderField("Location");
                        c.disconnect();
                        if (loc == null || loc.isEmpty()) throw new Exception("redirecionamento sem destino");
                        url = new URL(u, loc).toString();
                        continue;
                    }
                    InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    if (in != null) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            if (out.size() > 256 * 1024 * 1024) throw new Exception("resposta grande demais");
                        }
                        in.close();
                    }
                    JSObject hdrs = new JSObject();
                    for (Map.Entry<String, java.util.List<String>> e : c.getHeaderFields().entrySet()) {
                        if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) continue;
                        StringBuilder v = new StringBuilder();
                        for (String part : e.getValue()) {
                            if (v.length() > 0) v.append(", ");
                            v.append(part);
                        }
                        hdrs.put(e.getKey().toLowerCase(Locale.US), v.toString());
                    }
                    c.disconnect();
                    JSObject r = new JSObject();
                    r.put("status", status);
                    r.put("headers", hdrs);
                    r.put("body", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
                    r.put("finalUrl", url);
                    call.resolve(r);
                    return;
                }
                throw new Exception("redirecionou demais");
            } catch (Exception e) {
                String m = e.getMessage();
                call.reject(m == null ? String.valueOf(e) : m);
            }
        }).start();
    }
}
