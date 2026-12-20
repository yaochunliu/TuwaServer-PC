import com.tuwa.pc.data.*;
import java.io.File;
import java.util.*;

/**
 * 统计 HD 各类音频块的加密情况：
 * - 明文 ID3（'I','D','3'）
 * - 明文 MP3 帧同步（0xFF 0xEx/0xFx）
 * - 其他（真加密？）
 */
public class AudioStat {
    public static void main(String[] a) throws Exception {
        HdFileParser.HdFile h = HdFileParser.parse(new File(a[0]));
        int id3 = 0, mp3Frame = 0, other = 0;
        Map<String, Integer> byKind = new TreeMap<>();
        List<String> others = new ArrayList<String>();
        for (HdFileParser.HdPoem p : h.getPoems()) {
            for (HdFileParser.HdPoem.AudioRef r : p.audioRefs()) {
                int off = (int) r.getOffset();
                int len = (int) r.getSize();
                byte[] raw = h.getRawData();
                if (off < 0 || off + len > raw.length) continue;
                byte[] head = Arrays.copyOfRange(raw, off, Math.min(off + 8, raw.length));
                boolean isId3 = head.length >= 3 && head[0] == 'I' && head[1] == 'D' && head[2] == '3';
                boolean isFrame = head.length >= 2 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xE0) == 0xE0;
                String k = r.getKind();
                if (isId3) { id3++; byKind.merge(k + "/ID3明文", 1, Integer::sum); }
                else if (isFrame) { mp3Frame++; byKind.merge(k + "/MP3帧明文", 1, Integer::sum); }
                else {
                    other++;
                    byKind.merge(k + "/其他", 1, Integer::sum);
                    if (others.size() < 5) others.add(k + " off=" + off + " len=" + len
                            + " head=" + String.format("%02X %02X %02X %02X", head[0], head[1], head[2], head[3]));
                }
            }
        }
        System.out.println("ID3明文=" + id3 + "  MP3帧明文=" + mp3Frame + "  其他=" + other);
        System.out.println(byKind);
        for (String s : others) System.out.println("  其他样例: " + s);
    }
}
