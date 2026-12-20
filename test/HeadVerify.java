import com.tuwa.pc.data.HdCrypto;
import java.nio.file.*;
public class HeadVerify {
    public static void main(String[] a) throws Exception {
        byte[] d = Files.readAllBytes(Paths.get("/root/.codebuddy/artifact/tuwa_pc/test_out.hd"));
        HdCrypto c = HdCrypto.INSTANCE;
        // 用无符号掩码比较
        long crcFile  = HdCrypto.u32(d,36) & 0xFFFFFFFFL;
        long crcCalc  = c.headerCrc32(d) & 0xFFFFFFFFL;
        long h1File   = HdCrypto.u32(d,8)  & 0xFFFFFFFFL;
        long h2File   = HdCrypto.u32(d,12) & 0xFFFFFFFFL;
        long[] hh = c.computeHeaderHashes(d);
        long h1Calc = hh[0] & 0xFFFFFFFFL, h2Calc = hh[1] & 0xFFFFFFFFL;
        System.out.printf("CRC32  文件内=0x%08x  重算=0x%08x  %s%n", crcFile, crcCalc, crcFile==crcCalc?"OK":"FAIL");
        System.out.printf("HASH1  文件内=0x%08x  重算=0x%08x  %s%n", h1File, h1Calc, h1File==h1Calc?"OK":"FAIL");
        System.out.printf("HASH2  文件内=0x%08x  重算=0x%08x  %s%n", h2File, h2Calc, h2File==h2Calc?"OK":"FAIL");
        System.out.println("MD5(自实现) vs java.security 交叉验证:");
        byte[] mine = c.md5("hello world".getBytes("UTF-8"));
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
        byte[] theirs = md.digest("hello world".getBytes("UTF-8"));
        System.out.println("  自实现: " + hex(mine));
        System.out.println("  标准库: " + hex(theirs));
        System.out.println("  一致: " + java.util.Arrays.equals(mine, theirs));
    }
    static String hex(byte[] b){StringBuilder s=new StringBuilder();for(byte x:b)s.append(String.format("%02x",x));return s.toString();}
}
