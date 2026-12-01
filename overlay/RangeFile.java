package com.getcapacitor;

import android.webkit.WebResourceResponse;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pedidos de trecho (Range) de arquivos do celular: devolve so os bytes pedidos, a partir do ponto certo.
 * O servidor padrao do Capacitor devolvia o arquivo inteiro desde o comeco, o que enchia a memoria
 * (e travava o app) ao abrir videos grandes da biblioteca.
 */
final class RangeFile {
    private RangeFile() {}

    /** limita um arquivo ao trecho [inicio, inicio + len) */
    static final class Bounded extends InputStream {
        private final FileInputStream in;
        private long left;

        Bounded(FileInputStream in, long start, long len) throws IOException {
            this.in = in;
            this.left = len;
            in.getChannel().position(start);
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int n) throws IOException {
            if (left <= 0) return -1;
            if (n <= 0) return 0;
            int r = in.read(b, off, (int) Math.min((long) n, left));
            if (r > 0) left -= r;
            return r;
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0 || left <= 0) return 0;
            long s = in.skip(Math.min(n, left));
            if (s > 0) left -= s;
            return s;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.max(0L, Math.min(left, (long) in.available()));
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /** devolve {inicio, fim} (inclusivos); {-1, -1} se o pedido passa do fim do arquivo; null se nao der para entender */
    static long[] parse(String h, long total) {
        try {
            if (h == null || total <= 0) return null;
            String s = h.trim().toLowerCase(Locale.ROOT);
            if (!s.startsWith("bytes=") || s.indexOf(',') >= 0) return null;
            s = s.substring(6).trim();
            int d = s.indexOf('-');
            if (d < 0) return null;
            String a = s.substring(0, d).trim();
            String b = s.substring(d + 1).trim();
            long st;
            long en;
            if (a.isEmpty()) {
                long n = Long.parseLong(b);
                if (n <= 0) return null;
                st = Math.max(0L, total - n);
                en = total - 1;
            } else {
                st = Long.parseLong(a);
                en = b.isEmpty() ? total - 1 : Long.parseLong(b);
            }
            if (st < 0) return null;
            if (st >= total) return new long[] { -1L, -1L };
            if (en < st) return null;
            if (en >= total) en = total - 1;
            return new long[] { st, en };
        } catch (Exception e) {
            return null;
        }
    }

    static String mime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        int i = n.lastIndexOf('.');
        String e = i < 0 ? "" : n.substring(i + 1);
        switch (e) {
            case "mp4":
            case "m4v":
                return "video/mp4";
            case "mkv":
                return "video/x-matroska";
            case "webm":
                return "video/webm";
            case "mov":
                return "video/quicktime";
            case "mp3":
                return "audio/mpeg";
            case "m4a":
                return "audio/mp4";
            case "aac":
                return "audio/aac";
            case "ogg":
            case "opus":
                return "audio/ogg";
            case "wav":
                return "audio/wav";
            case "flac":
                return "audio/flac";
            case "srt":
            case "vtt":
            case "ass":
            case "ssa":
                return "text/plain";
            default:
                return "application/octet-stream";
        }
    }

    /** resposta de trecho de um arquivo local; null = deixa o Capacitor responder do jeito dele */
    static WebResourceResponse respond(String path, String range, Map<String, String> base, String encoding) {
        FileInputStream in = null;
        try {
            File f = new File(path.replace(Bridge.CAPACITOR_FILE_START, ""));
            if (!f.isFile() || !f.canRead()) return null;
            long total = f.length();
            long[] r = parse(range, total);
            if (r == null) return null;
            Map<String, String> h = new HashMap<>(base);
            h.put("Accept-Ranges", "bytes");
            String mime = mime(f.getName());
            if (r[0] < 0) {
                h.put("Content-Range", "bytes */" + total);
                return new WebResourceResponse(mime, encoding, 416, "Range Not Satisfiable", h, new ByteArrayInputStream(new byte[0]));
            }
            long len = r[1] - r[0] + 1;
            in = new FileInputStream(f);
            InputStream body = new Bounded(in, r[0], len);
            h.put("Content-Range", "bytes " + r[0] + "-" + r[1] + "/" + total);
            h.put("Content-Length", String.valueOf(len));
            return new WebResourceResponse(mime, encoding, 206, "Partial Content", h, body);
        } catch (Throwable e) {
            try {
                if (in != null) in.close();
            } catch (Exception x) {
                // ignora
            }
            return null;
        }
    }
}
