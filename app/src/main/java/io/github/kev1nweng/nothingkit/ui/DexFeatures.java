/*
 * Copied from Nothing Tweaks (https://github.com/GHOSTxASR/Nothing-tweaks, MIT License), DexFeatures.java:
 * package and visibility changed.
 */
package io.github.kev1nweng.nothingkit.ui;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads the NTF_* int constants of com.nothing.NtFeatures straight out of the
 * phone's /system/framework/framework.jar (a tiny DEX reader, no dexdump needed).
 * Same idea as the PC tool: never trust hardcoded bit numbers across updates.
 */
public final class DexFeatures {
    private static final String CLASS = "Lcom/nothing/NtFeatures;";

    public static Map<String, Integer> read(String jarPath) throws Exception {
        Map<String, Integer> out = new HashMap<>();
        try (ZipFile zip = new ZipFile(jarPath)) {
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().matches("classes\\d*\\.dex")) continue;
                byte[] dex;
                try (InputStream in = zip.getInputStream(e)) { dex = readAll(in); }
                if (new Dex(dex).collect(out)) return out;
            }
        }
        return out;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(1 << 20);
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    private static final class Dex {
        final byte[] b;
        int pos;

        Dex(byte[] b) { this.b = b; }

        int u4(int o) { return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16 | (b[o + 3] & 0xff) << 24; }
        int u2(int o) { return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8; }

        int uleb() {
            int r = 0, s = 0, x;
            do { x = b[pos++] & 0xff; r |= (x & 0x7f) << s; s += 7; } while ((x & 0x80) != 0);
            return r;
        }

        String str(int idx) {
            int off = u4(u4(0x3C) + idx * 4);
            pos = off;
            uleb(); // utf16 length
            int start = pos;
            while (b[pos] != 0) pos++;
            return new String(b, start, pos - start, java.nio.charset.StandardCharsets.UTF_8);
        }

        String type(int idx) { return str(u4(u4(0x44) + idx * 4)); }

        boolean collect(Map<String, Integer> out) {
            if (b.length < 0x70 || b[0] != 'd' || b[1] != 'e' || b[2] != 'x') return false;
            int classDefs = u4(0x60), classOff = u4(0x64), fieldOff = u4(0x54);
            for (int i = 0; i < classDefs; i++) {
                int cd = classOff + i * 32;
                if (!CLASS.equals(type(u4(cd)))) continue;
                int dataOff = u4(cd + 24), valOff = u4(cd + 28);
                if (dataOff == 0) return false;
                pos = dataOff;
                int nStatic = uleb();
                uleb(); uleb(); uleb();
                int[] fields = new int[nStatic];
                int idx = 0;
                for (int f = 0; f < nStatic; f++) { idx += uleb(); uleb(); fields[f] = idx; }
                if (valOff == 0) return false;
                pos = valOff;
                int nVals = uleb();
                for (int v = 0; v < nVals && v < nStatic; v++) {
                    int hdr = b[pos++] & 0xff, vt = hdr & 0x1f, arg = hdr >> 5;
                    Long val = null;
                    if (vt == 0x04 || vt == 0x00 || vt == 0x02) { // int / byte / short, sign-extended LE
                        long x = 0;
                        for (int k = 0; k <= arg; k++) x |= (long) (b[pos + k] & 0xff) << (8 * k);
                        int bits = 8 * (arg + 1);
                        x = (x << (64 - bits)) >> (64 - bits);
                        val = x;
                        pos += arg + 1;
                    } else {
                        skipValue(vt, arg);
                    }
                    int fid = fieldOff + fields[v] * 8;
                    int savedPos = pos;
                    String fType = type(u2(fid + 2));
                    String name = str(u4(fid + 4));
                    pos = savedPos;
                    if (val != null && "I".equals(fType) && name.startsWith("NTF_")) out.put(name, val.intValue());
                }
                return true;
            }
            return false;
        }

        void skipValue(int vt, int arg) {
            switch (vt) {
                case 0x1c: skipArray(); break;
                case 0x1d: skipAnnotation(); break;
                case 0x1e: case 0x1f: break;
                default: pos += arg + 1;
            }
        }

        void skipArray() {
            int n = uleb();
            for (int i = 0; i < n; i++) { int h = b[pos++] & 0xff; skipValue(h & 0x1f, h >> 5); }
        }

        void skipAnnotation() {
            uleb();
            int n = uleb();
            for (int i = 0; i < n; i++) { uleb(); int h = b[pos++] & 0xff; skipValue(h & 0x1f, h >> 5); }
        }
    }

    private DexFeatures() {}
}
