import com.tuwa.pc.data.*;
import java.io.File;

/** 检查 Mp3Extractor 无法解析的音频块到底是什么内容。 */
public class InspectFail {
    public static void main(String[] a) throws Exception {
        HdFileParser.HdFile h = HdFileParser.parse(new File(a[0]));
        int n = 0;
        for (HdFileParser.HdPoem p : h.getPoems()) {
            for (HdFileParser.HdPoem.AudioRef r : p.audioRefs()) {
                byte[] raw = h.audioBlock(r.getOffset(), r.getSize());
                if (raw == null || raw.length == 0) continue;
                if (Mp3Extractor.INSTANCE.extract(raw) != null) continue;
                n++;
                if (n > 6) continue;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < Math.min(48, raw.length); i++) sb.append(String.format("%02X ", raw[i]));
                System.out.println(r.getKind() + " len=" + raw.length + " head=" + sb);
                // 统计 0xFF 0xEx 出现次数
                int sync = 0;
                for (int i = 0; i + 1 < raw.length; i++) {
                    if ((raw[i] & 0xFF) == 0xFF && (raw[i + 1] & 0xE0) == 0xE0) sync++;
                }
                System.out.println("    帧同步候选=" + sync);
            }
        }
        System.out.println("总计失败=" + n);
    }
}
