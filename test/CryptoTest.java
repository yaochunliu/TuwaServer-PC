import com.tuwa.pc.data.HdCrypto;
import com.tuwa.pc.data.HdFileGenerator;
import com.tuwa.pc.model.Book;
import java.io.File;
import java.util.*;

public class CryptoTest {
    public static void main(String[] args) throws Exception {
        HdCrypto c = HdCrypto.INSTANCE;

        // 1. 密钥派生验证
        System.out.println("=== 密钥派生 ===");
        for (int id : new int[]{10034, 1093, 11496, 1, 9999}) {
            byte[] k = c.keyDerive(id);
            StringBuilder sb = new StringBuilder();
            boolean printable = true;
            for (byte b : k) {
                int v = b & 0xFF;
                sb.append(String.format("%02x ", v));
                if (v < 0x21 || v > 0x7E) printable = false;
            }
            System.out.printf("bookId=%-6d key=%s printable=%s%n", id, sb.toString().trim(), printable);
        }

        // 2. 加密→解密往返（互逆性）
        System.out.println("\n=== 往返加密互逆性 ===");
        byte[] key = c.keyDerive(10034);
        String[] samples = {"静夜思", "床前明月光，疑是地上霜。举头望明月，低头思故乡。", "A", "1234567890123456", ""};
        for (String s : samples) {
            byte[] raw = s.getBytes("UTF-8");
            int storedLen = raw.length + 1;
            byte[] block = new byte[storedLen];
            System.arraycopy(raw, 0, block, 0, raw.length);
            block[storedLen-1] = 0;
            byte[] enc = c.encryptTextBlock(block, key, storedLen);
            byte[] dec = c.decryptTextBlock(enc, key, storedLen);
            boolean ok = Arrays.equals(block, dec);
            String recovered = new String(dec, 0, Math.max(0, dec.length-1), "UTF-8");
            System.out.printf("len=%-3d 往返=%s 原文='%s' 恢复='%s'%n",
                storedLen, ok ? "OK" : "FAIL", s, recovered);
        }

        // 3. 生成 .hd 并验证头校验
        System.out.println("\n=== .hd 生成与头校验 ===");
        List<HdFileGenerator.PoemItem> poems = new ArrayList<>();
        poems.add(new HdFileGenerator.PoemItem("静夜思","李白","唐","床前明月光，疑是地上霜。举头望明月，低头思故乡。"));
        poems.add(new HdFileGenerator.PoemItem("春晓","孟浩然","唐","春眠不觉晓，处处闻啼鸟。夜来风雨声，花落知多少。"));
        File out = new File("/root/.codebuddy/artifact/tuwa_pc/test_out.hd");
        HdFileGenerator gen = HdFileGenerator.INSTANCE;
        int fileId = gen.generate(out, "唐诗三百首", poems);
        System.out.println("生成书号 fileId=" + fileId + " 文件=" + out.getAbsolutePath());
        byte[] data = java.nio.file.Files.readAllBytes(out.toPath());
        System.out.println("文件大小=" + data.length + " 字节");

        // 验证头
        int magic = HdCrypto.u32(data, 0);
        int metaCount = HdCrypto.u32(data, 16);
        int flags = HdCrypto.u32(data, 20);
        int groupCount = HdCrypto.u32(data, 28);
        int totalSize = HdCrypto.u32(data, 32);
        long crcInFile = HdCrypto.u32(data, 36);
        long crcComputed = c.headerCrc32(data);
        System.out.printf("head: bookId=%d metaCount=%d flags=0x%08x groupCount=%d totalSize=%d%n",
            magic, metaCount, flags, groupCount, totalSize);
        System.out.printf("CRC32: 文件内=0x%08x 重算=0x%08x %s%n", crcInFile, crcComputed,
            (crcInFile == crcComputed) ? "OK" : "FAIL");
        long[] h = c.computeHeaderHashes(data);
        long h1 = HdCrypto.u32(data, 8), h2 = HdCrypto.u32(data, 12);
        System.out.printf("MD5哈希: 文件内=%08x/%08x 重算=%08x/%08x %s%n",
            h1, h2, h[0], h[1], (h1==h[0] && h2==h[1]) ? "OK" : "FAIL");
        System.out.printf("totalSize校验: totalSize=%d 实际=%d %s%n",
            totalSize, data.length-40, (totalSize == data.length-40) ? "OK":"FAIL");

        // 4. 解析回读验证（用解密逻辑读回书名）
        System.out.println("\n=== 解析回读 ===");
        byte[] key2 = c.keyDerive(fileId);
        int metaTableOff = 40;
        for (int i = 0; i < metaCount; i++) {
            int o = metaTableOff + i*12;
            int kind = (data[o]&0xFF) | ((data[o+1]&0xFF)<<8);
            int id   = (data[o+2]&0xFF) | ((data[o+3]&0xFF)<<8);
            int len  = HdCrypto.u32(data, o+4);
            int off  = HdCrypto.u32(data, o+8);
            byte[] blk = Arrays.copyOfRange(data, off, Math.min(off+len, data.length));
            boolean enc = (kind & 0x0200) != 0;
            if (enc) blk = c.decryptTextBlock(blk, key2, len);
            String txt = "";
            int realLen = blk.length;
            while (realLen > 0 && blk[realLen-1] == 0) realLen--;
            txt = new String(blk, 0, realLen, "UTF-8");
            System.out.printf("  meta[%d] kind=0x%04x id=%d len=%d enc=%s val='%s'%n",
                i, kind, id, len, enc, txt);
        }
        System.out.println("\n全部测试完成。");
    }
}
