package com.tem.minerador;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * Le as legendas de texto de dentro de um MKV direto do arquivo, no Android.
 * Antes o app puxava o arquivo inteiro (centenas de MB) pelo WebView so para achar as falas;
 * agora o Android anda pelos blocos e devolve so o texto das faixas pedidas.
 * Nao depende de nada do Android: da para testar em qualquer Java.
 * O que o app (JavaScript) ja leu do cabecalho (faixas, escala de tempo) nao e lido de novo aqui:
 * a varredura comeca no primeiro Cluster.
 */
final class MkvScan {
    private static final int BIG = 1 << 20;
    private static final int SMALL = 64 << 10;
    private static final long NEAR = 128L << 10;
    private static final int MAX_BLOCK = 1 << 20;

    private final RandomAccessFile f;
    private final long size;
    private final byte[] buf = new byte[BIG];
    private long bp = 0;
    private int bl = 0;
    private long bytesRead = 0;

    private boolean[] want = new boolean[256];
    private Set<Integer> wantMore = null;

    // resultado da ultima leitura de cabecalho de elemento
    private long hid, hsz;
    private int hlen;

    private final StringBuilder out = new StringBuilder(1 << 16);
    private int n = 0;
    private boolean truncated = false;
    private long maxChars;

    private MkvScan(RandomAccessFile f) throws IOException {
        this.f = f;
        this.size = f.length();
    }

    /**
     * @param start primeiro byte do primeiro Cluster (dentro do Segment)
     * @param end   fim do Segment (0 = fim do arquivo)
     * @param tracks numeros das faixas de legenda (texto) que interessam
     * @param maxChars limite de texto devolvido (protege a memoria)
     * @return JSON: {"blocks":[[faixa,tempo,duracao,"texto"],...],"n":N,"trunc":false,"bytes":B,"ms":M}
     *         tempo e duracao estao na escala de tempo do arquivo; duracao -1 = o bloco nao diz.
     */
    static String scan(String path, long start, long end, int[] tracks, long maxChars) throws IOException {
        long t0 = System.nanoTime();
        RandomAccessFile f = new RandomAccessFile(path, "r");
        try {
            MkvScan s = new MkvScan(f);
            s.maxChars = maxChars;
            for (int t : tracks) s.addWant(t);
            if (end <= 0 || end > s.size) end = s.size;
            if (start < 0 || start >= end) throw new IOException("comeco invalido");
            s.walk(start, end);
            long ms = (System.nanoTime() - t0) / 1000000L;
            return "{\"blocks\":[" + s.out + "],\"n\":" + s.n + ",\"trunc\":" + s.truncated + ",\"bytes\":" + s.bytesRead + ",\"ms\":" + ms + "}";
        } finally {
            try {
                f.close();
            } catch (IOException e) {
                // ignora
            }
        }
    }

    private void addWant(int t) {
        if (t >= 0 && t < want.length) {
            want[t] = true;
        } else if (t >= want.length) {
            if (wantMore == null) wantMore = new HashSet<>();
            wantMore.add(t);
        }
    }

    private boolean isWanted(long t) {
        if (t < 0) return false;
        if (t < want.length) return want[(int) t];
        return wantMore != null && wantMore.contains((int) t);
    }

    // ---------- leitura com buffer ----------

    private boolean fill(long pos) throws IOException {
        if (pos < 0 || pos >= size) return false;
        long gap = pos - (bp + bl);
        int w = (gap >= 0 && gap <= NEAR) ? BIG : SMALL;
        // quem le para tras ou salta muito leva um trecho pequeno; quem vem em sequencia leva um grande
        int cnt = (int) Math.min((long) w, size - pos);
        f.seek(pos);
        int got = 0;
        while (got < cnt) {
            int r = f.read(buf, got, cnt - got);
            if (r < 0) break;
            got += r;
        }
        bp = pos;
        bl = got;
        bytesRead += got;
        return got > 0;
    }

    private int at(long pos) throws IOException {
        if (pos >= bp && pos < bp + bl) return buf[(int) (pos - bp)] & 0xFF;
        if (!fill(pos)) return -1;
        return buf[0] & 0xFF;
    }

    private byte[] bytes(long pos, int len) throws IOException {
        byte[] o = new byte[len];
        if (pos >= bp && pos + len <= bp + bl) {
            System.arraycopy(buf, (int) (pos - bp), o, 0, len);
            return o;
        }
        f.seek(pos);
        f.readFully(o);
        bytesRead += len;
        return o;
    }

    /** numero sem sinal de ate 8 bytes */
    private long uint(long pos, long len) throws IOException {
        long v = 0;
        for (long i = 0; i < len && i < 8; i++) {
            int b = at(pos + i);
            if (b < 0) break;
            v = (v << 8) | b;
        }
        return v;
    }

    /** le o cabecalho (id + tamanho) de um elemento EBML; deixa o resultado em hid/hsz/hlen */
    private boolean head(long pos) throws IOException {
        int b0 = at(pos);
        if (b0 <= 0) return false;
        int il = Integer.numberOfLeadingZeros(b0) - 24 + 1;
        if (il > 4) return false;
        long id = b0;
        for (int i = 1; i < il; i++) {
            int b = at(pos + i);
            if (b < 0) return false;
            id = (id << 8) | b;
        }
        int s0 = at(pos + il);
        if (s0 <= 0) return false;
        int sl = Integer.numberOfLeadingZeros(s0) - 24 + 1;
        if (sl > 8) return false;
        long v = s0 & (0xFF >> sl);
        boolean unk = v == (0xFF >> sl);
        for (int i = 1; i < sl; i++) {
            int b = at(pos + il + i);
            if (b < 0) return false;
            v = (v << 8) | b;
            if (b != 255) unk = false;
        }
        hid = id;
        hsz = unk ? -1 : v;
        hlen = il + sl;
        return true;
    }

    private static boolean isTop(long id) {
        return id == 0x1F43B675L || id == 0x1C53BB6BL || id == 0x1254C367L || id == 0x1043A770L
            || id == 0x1941A469L || id == 0x114D9B74L || id == 0x1549A966L || id == 0x1654AE6BL;
    }

    // ---------- varredura ----------

    private void walk(long p, long end) throws IOException {
        while (p < end && !truncated) {
            if (!head(p)) break;
            long id = hid, sz = hsz;
            long dp = p + hlen;
            long de = sz < 0 ? end : Math.min(end, dp + sz);
            if (id == 0x1F43B675L) {
                long q = dp, t0 = 0;
                while (q < de && !truncated) {
                    if (!head(q)) break;
                    long xid = hid, xs = hsz;
                    int xl = hlen;
                    if (isTop(xid)) {
                        de = q;
                        break;
                    }
                    if (xs < 0) break;
                    long cp = q + xl, ce = Math.min(size, cp + xs);
                    if (xid == 0xE7L) {
                        t0 = uint(cp, xs);
                    } else if (xid == 0xA3L) {
                        block(cp, ce, t0, -1);
                    } else if (xid == 0xA0L) {
                        long bs = 0, be = 0, dur = -1;
                        boolean has = false;
                        long k = cp;
                        while (k < ce) {
                            if (!head(k)) break;
                            long kid = hid, ks = hsz;
                            int kl = hlen;
                            if (ks < 0) break;
                            long ds = k + kl, ke = Math.min(ce, ds + ks);
                            if (kid == 0xA1L) {
                                bs = ds;
                                be = ke;
                                has = true;
                            } else if (kid == 0x9BL) {
                                dur = uint(ds, ke - ds);
                            }
                            k = ds + ks;
                        }
                        if (has) block(bs, be, t0, dur);
                    }
                    q = cp + xs;
                }
                p = sz < 0 ? q : de;
                continue;
            }
            p = de;
        }
    }

    private void block(long cp, long ce, long t0, long dur) throws IOException {
        int h0 = at(cp);
        if (h0 <= 0) return;
        int l = Integer.numberOfLeadingZeros(h0) - 24 + 1;
        if (l > 4) return;
        long tn = h0 & (0xFF >> l);
        for (int i = 1; i < l; i++) {
            int b = at(cp + i);
            if (b < 0) return;
            tn = (tn << 8) | b;
        }
        if (!isWanted(tn)) return;
        int b1 = at(cp + l), b2 = at(cp + l + 1);
        if (b1 < 0 || b2 < 0) return;
        int tc = (b1 << 8) | b2;
        if ((tc & 0x8000) != 0) tc -= 0x10000;
        long ds = cp + l + 3;
        long len = ce - ds;
        if (len < 0 || len > MAX_BLOCK) return;
        String text = new String(bytes(ds, (int) len), StandardCharsets.UTF_8);
        if (out.length() > 0) out.append(',');
        out.append('[').append(tn).append(',').append(t0 + tc).append(',').append(dur).append(',');
        jstr(out, text);
        out.append(']');
        n++;
        if (out.length() > maxChars) truncated = true;
    }

    private static void jstr(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }
}
