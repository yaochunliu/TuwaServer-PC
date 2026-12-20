import com.tuwa.pc.data.*;
import java.io.File;
import java.util.*;

public class CryptoProbe {
    static String hex(byte[] b, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, b.length); i++) sb.append(String.format("%02X ", b[i]));
        return sb.toString();
    }

    public static void main(String[] a) throws Exception {
        File f = new File(a[0]);
        byte[] all = java.nio.file.Files.readAllBytes(f.toPath());
        HdFileParser.HdFile h = HdFileParser.parse(f);
        byte[] key = h.getCryptoKey();
        System.out.println("key=[" + new String(key) + "] bookId=" + h.getHeader().getFileId());

        byte[] goodRaw = null;
        byte[] badRaw = null;
        int badOff = -1, badLen = 0;
        for (HdFileParser.HdPoem p : h.getPoems()) {
            for (HdFileParser.HdPoem.AudioRef r : p.audioRefs()) {
                byte[] b = h.audioBlock(r.getOffset(), r.getSize());
                if (b == null || b.length < 16) continue;
                boolean id3 = b[0] == 'I' && b[1] == 'D' && b[2] == '3';
                boolean frame = (b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0;
                if (id3 && goodRaw == null) {
                    goodRaw = Arrays.copyOfRange(all, (int) r.getOffset(), (int) r.getOffset() + (int) r.getSize());
                }
                if (!id3 && !frame && badRaw == null) {
                    badRaw = Arrays.copyOfRange(all, (int) r.getOffset(), (int) r.getOffset() + (int) r.getSize());
                    badOff = (int) r.getOffset();
                    badLen = (int) r.getSize();
                }
            }
            if (goodRaw != null && badRaw != null) break;
        }
        if (goodRaw == null || badRaw == null) { System.out.println("sample missing"); return; }
        System.out.println("GOOD raw head = " + hex(goodRaw, 32));
        System.out.println("BAD  raw head = " + hex(badRaw, 32) + " off=" + badOff + " len=" + badLen);

        System.out.println("--- current: CBC(IV=0) n=128 ---");
        System.out.println(hex(h.audioBlock(badOff, badLen), 32));

        System.out.println("--- try n variants (CBC IV=0) ---");
        for (int n : new int[]{16, 32, 64, 96, 128, 256, 512, 1024}) {
            if (n > badRaw.length) continue;
            byte[] out = HdCrypto.INSTANCE.decryptCbc(key, badRaw, 0, n);
            boolean id3 = out[0] == 'I' && out[1] == 'D' && out[2] == '3';
            boolean frame = (out[0] & 0xFF) == 0xFF && (out[1] & 0xE0) == 0xE0;
            String mark = id3 ? "  <<< ID3" : (frame ? "  <<< FRAME" : "");
            System.out.println("n=" + n + " -> " + hex(out, 16) + mark);
        }

        System.out.println("--- decrypt whole block (n=len) first 32 ---");
        byte[] full = HdCrypto.INSTANCE.decryptCbc(key, badRaw, 0, badRaw.length);
        System.out.println(hex(full, 32));

        System.out.println("--- try decrypt from raw at badOff-8 / badOff+8 ---");
        for (int shift : new int[]{-16, -8, 8, 16}) {
            int off = badOff + shift;
            if (off < 0 || off + 16 > all.length) continue;
            byte[] probe = Arrays.copyOfRange(all, off, off + 16);
            byte[] out = HdCrypto.INSTANCE.decryptCbc(key, probe, 0, 16);
            System.out.println("shift=" + shift + " -> " + hex(out, 16));
        }
    }
}
