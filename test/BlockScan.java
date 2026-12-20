import com.tuwa.pc.data.*;
import java.io.File;
import java.util.*;

/** 扫描 HD 内所有 etype=3/4 块，统计位图与音频的真实分布。 */
public class BlockScan {
    public static void main(String[] a) throws Exception {
        for (String path : a) {
            File f = new File(path);
            HdFileParser.HdFile h = HdFileParser.parse(f);
            if (h == null) { System.out.println(path + " 解析失败"); continue; }
            byte[] raw = h.getRawData();
            int bitmap = 0, audioish = 0, other = 0;
            Map<String, Integer> byEid = new TreeMap<>();
            for (HdFileParser.HdPoem p : h.getPoems()) {
                for (HdFileParser.HdEntry e : p.getEntries()) {
                    if (e.getType() != 3 && e.getType() != 4) continue;
                    int off = (int) e.getParam2();
                    int len = (int) e.getParam1();
                    if (off <= 0 || len <= 0 || off + len > raw.length) continue;
                    byte[] blk = Arrays.copyOfRange(raw, off, off + len);
                    String tag;
                    if (HdFileParser.isBitmapBlock(blk)) { bitmap++; tag = "位图"; }
                    else if (HdFileParser.HdFile.isPlainAudio(blk)) { audioish++; tag = "音频"; }
                    else { other++; tag = "其他"; }
                    byEid.merge("type" + e.getType() + "/id" + e.getId() + "/" + tag, 1, Integer::sum);
                }
            }
            System.out.println("== " + f.getName() + " poems=" + h.getTotalPoems()
                    + " 位图=" + bitmap + " 音频=" + audioish + " 其他=" + other);
            byEid.forEach((k, v) -> System.out.println("     " + k + " = " + v));
        }
    }
}
