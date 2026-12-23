package app.perch.core;

/** Small QR encoder: byte mode, error correction level L, versions 1 to 5 (up to 106 characters). */
public final class Qr {
    private static final int[] DATA = {19, 34, 55, 80, 108}, EC = {7, 10, 15, 20, 26};
    private final int n;
    private final boolean[][] on, fixed;

    private Qr(int version) {
        n = 17 + 4 * version;
        on = new boolean[n][n];
        fixed = new boolean[n][n];
    }

    /** Rows of 1 (dark) and 0 (light), or null if the text is too long. */
    public static String[] encode(String text) {
        byte[] t = Mp4.ascii(text);
        int v = 1;
        while (v <= 5 && t.length > DATA[v - 1] - 2) v++;
        if (v > 5) return null;
        int nd = DATA[v - 1], ne = EC[v - 1];
        byte[] all = new byte[nd + ne];
        int[] pos = {0};
        put(all, pos, 4, 4);
        put(all, pos, t.length, 8);
        for (byte b : t) put(all, pos, b & 255, 8);
        pos[0] = Math.min(nd * 8, pos[0] + 4);
        for (int i = (pos[0] + 7) / 8, k = 0; i < nd; i++, k++) all[i] = (byte) (k % 2 == 0 ? 0xec : 0x11);
        byte[] ec = reedSolomon(all, nd, ne);
        System.arraycopy(ec, 0, all, nd, ne);

        Qr best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int m = 0; m < 8; m++) {
            Qr q = new Qr(v);
            q.draw(v, all, m);
            int s = q.score();
            if (s < bestScore) { bestScore = s; best = q; }
        }
        String[] rows = new String[best.n];
        for (int y = 0; y < best.n; y++) {
            StringBuilder s = new StringBuilder();
            for (int x = 0; x < best.n; x++) s.append(best.on[y][x] ? '1' : '0');
            rows[y] = s.toString();
        }
        return rows;
    }

    private static void put(byte[] b, int[] pos, int v, int bits) {
        for (int i = bits - 1; i >= 0; i--, pos[0]++) if ((v >> i & 1) != 0) b[pos[0] >> 3] |= 128 >> (pos[0] & 7);
    }

    private static int mul(int a, int b) {
        int r = 0;
        for (int i = 7; i >= 0; i--) {
            r = r << 1 ^ (r >> 7) * 0x11d;
            r ^= (b >> i & 1) * a;
        }
        return r & 255;
    }

    private static byte[] reedSolomon(byte[] d, int nd, int ne) {
        int[] gen = new int[ne];
        gen[ne - 1] = 1;
        int root = 1;
        for (int i = 0; i < ne; i++) {
            for (int j = 0; j < ne; j++) {
                gen[j] = mul(gen[j], root);
                if (j + 1 < ne) gen[j] ^= gen[j + 1];
            }
            root = mul(root, 2);
        }
        byte[] r = new byte[ne];
        for (int i = 0; i < nd; i++) {
            int f = (d[i] ^ r[0]) & 255;
            System.arraycopy(r, 1, r, 0, ne - 1);
            r[ne - 1] = 0;
            for (int j = 0; j < ne; j++) r[j] ^= mul(gen[j], f);
        }
        return r;
    }

    private void set(int x, int y, boolean dark) {
        on[y][x] = dark;
        fixed[y][x] = true;
    }

    private void draw(int v, byte[] all, int mask) {
        for (int i = 0; i < n; i++) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0); }
        int[][] c = {{3, 3}, {n - 4, 3}, {3, n - 4}};
        for (int[] p : c)
            for (int dy = -4; dy <= 4; dy++)
                for (int dx = -4; dx <= 4; dx++) {
                    int x = p[0] + dx, y = p[1] + dy, d = Math.max(Math.abs(dx), Math.abs(dy));
                    if (x >= 0 && x < n && y >= 0 && y < n) set(x, y, d != 2 && d != 4);
                }
        if (v > 1)
            for (int dy = -2; dy <= 2; dy++)
                for (int dx = -2; dx <= 2; dx++) set(n - 7 + dx, n - 7 + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
        int data = 1 << 3 | mask, rem = data;
        for (int i = 0; i < 10; i++) rem = rem << 1 ^ (rem >> 9) * 0x537;
        int bits = (data << 10 | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) set(8, i, (bits >> i & 1) != 0);
        set(8, 7, (bits >> 6 & 1) != 0);
        set(8, 8, (bits >> 7 & 1) != 0);
        set(7, 8, (bits >> 8 & 1) != 0);
        for (int i = 9; i < 15; i++) set(14 - i, 8, (bits >> i & 1) != 0);
        for (int i = 0; i < 8; i++) set(n - 1 - i, 8, (bits >> i & 1) != 0);
        for (int i = 8; i < 15; i++) set(8, n - 15 + i, (bits >> i & 1) != 0);
        set(8, n - 8, true);
        int k = 0;
        for (int right = n - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < n; vert++)
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    int y = (right + 1 & 2) == 0 ? n - 1 - vert : vert;
                    if (fixed[y][x]) continue;
                    boolean b = k < all.length * 8 && (all[k >> 3] >> (7 - (k & 7)) & 1) != 0;
                    k++;
                    on[y][x] = b ^ masked(mask, x, y);
                }
        }
    }

    private static boolean masked(int m, int x, int y) {
        switch (m) {
            case 0: return (x + y) % 2 == 0;
            case 1: return y % 2 == 0;
            case 2: return x % 3 == 0;
            case 3: return (x + y) % 3 == 0;
            case 4: return (x / 3 + y / 2) % 2 == 0;
            case 5: return x * y % 2 + x * y % 3 == 0;
            case 6: return (x * y % 2 + x * y % 3) % 2 == 0;
            default: return ((x + y) % 2 + x * y % 3) % 2 == 0;
        }
    }

    private int score() {
        int s = 0, dark = 0;
        for (int a = 0; a < n; a++) {
            int rx = 0, ry = 0;
            for (int b = 0; b < n; b++) {
                if (on[a][b]) dark++;
                rx = b > 0 && on[a][b] == on[a][b - 1] ? rx + 1 : 1;
                ry = b > 0 && on[b][a] == on[b - 1][a] ? ry + 1 : 1;
                s += (rx == 5 ? 3 : rx > 5 ? 1 : 0) + (ry == 5 ? 3 : ry > 5 ? 1 : 0);
                if (a > 0 && b > 0 && on[a][b] == on[a - 1][b] && on[a][b] == on[a][b - 1] && on[a][b] == on[a - 1][b - 1]) s += 3;
            }
        }
        return s + Math.abs(dark * 20 - n * n * 10) / (n * n) * 10;
    }
}
