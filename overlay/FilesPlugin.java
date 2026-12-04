package com.tem.minerador;

import android.Manifest;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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

    /** miniaturas: uma de cada vez, em segundo plano, para nao pesar no aparelho */
    private static final ExecutorService THUMBS = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        } catch (Throwable e) {
            // ignora
        }
        r.run();
    }));

    /** enquanto um video abre ou toca, a varredura de arquivos e as miniaturas esperam (ate este instante) */
    private static volatile long hushUntil = 0;

    private static void hushWait(Scan sc) {
        while (true) {
            long left = hushUntil - System.currentTimeMillis();
            if (left <= 0) return;
            long w = Math.min(left, 100);
            try {
                Thread.sleep(w);
            } catch (InterruptedException e) {
                return;
            }
            if (sc != null) sc.deadline += w;
        }
    }

    /** o app avisa que um video esta abrindo ou tocando: a varredura e as miniaturas pausam por ms (0 = solta) */
    @PluginMethod
    public void hush(PluginCall call) {
        double ms = call.getDouble("ms", 0.0);
        hushUntil = ms > 0 ? System.currentTimeMillis() + (long) Math.min(ms, 60000.0) : 0;
        call.resolve();
    }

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
        hushWait(sc);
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
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable e) {
                // ignora
            }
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
            if (System.currentTimeMillis() < hushUntil) {
                r.put("skip", true);
                call.resolve(r);
                return;
            }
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
}
