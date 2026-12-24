package app.perch.core;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/** Compares PersonNet with the original model's output, prepared by the caller. */
public final class NetTest {
    public static void main(String[] a) throws Exception {
        PersonNet net = new PersonNet(new FileInputStream(a[0]));
        FloatBuffer in = ByteBuffer.wrap(Files.readAllBytes(Paths.get(a[1]))).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        FloatBuffer want = ByteBuffer.wrap(Files.readAllBytes(Paths.get(a[2]))).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] x = new float[3 * 352 * 352];
        float worst = 0;
        long t = 0;
        int n = in.remaining() / x.length;
        for (int r = 0; r < n; r++) {
            in.get(x);
            long t0 = System.nanoTime();
            List<PersonNet.Box> b = net.find(x, .5f);
            if (r >= n / 2) t += System.nanoTime() - t0;
            float[] o = net.raw();
            for (int i = 0; i < 85 * 22 * 22; i++) worst = Math.max(worst, Math.abs(o[i] - want.get()));
            if (r < 3) System.out.println(b.size() + " people, best " + (b.isEmpty() ? 0 : b.get(0).score));
        }
        System.out.println("largest difference " + worst + ", " + t / 1000000 / (n - n / 2) + " ms each");
    }
}
