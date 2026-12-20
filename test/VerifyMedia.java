import com.tuwa.pc.data.*;
import java.io.File;
import java.util.*;

/** 验证：导出音频能否被 Mp3Extractor 解析出合法 MP3 帧，以及图片位图能否解码。 */
public class VerifyMedia {
    public static void main(String[] a) throws Exception {
        HdFileParser.HdFile h = HdFileParser.parse(new File(a[0]));
        int mp3Ok = 0, mp3Fail = 0, imgOk = 0, imgFail = 0;
        int sampleOk = 0;
        for (HdFileParser.HdPoem p : h.getPoems()) {
            for (HdFileParser.HdPoem.AudioRef r : p.audioRefs()) {
                byte[] raw = h.audioBlock(r.getOffset(), r.getSize());
                if (raw == null || raw.length == 0) continue;
                Mp3Extractor.Mp3Result res = Mp3Extractor.INSTANCE.extract(raw);
                if (res != null && res.getMp3() != null && res.getMp3().length > 0) {
                    mp3Ok++;
                    if (sampleOk < 3) {
                        System.out.println("  MP3 样例 " + r.getKind() + " len=" + raw.length
                                + " -> mp3=" + res.getMp3().length
                                + " rate=" + res.getHeader().getSampleRate()
                                + " head=" + String.format("%02X %02X %02X %02X",
                                    res.getMp3()[0], res.getMp3()[1], res.getMp3()[2], res.getMp3()[3]));
                        sampleOk++;
                    }
                } else {
                    mp3Fail++;
                    if (mp3Fail <= 2) {
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < Math.min(8, raw.length); i++) sb.append(String.format("%02X ", raw[i]));
                        System.out.println("  解析失败样例 head=" + sb);
                    }
                }
            }
            for (byte[] img : p.getImages()) {
                BinTcFileParser.Bitmap b = BinTcFileParser.decodeBitmap(img);
                if (b != null && b.getWidth() > 0 && b.getHeight() > 0) imgOk++;
                else imgFail++;
            }
        }
        System.out.println("音频: 可解析=" + mp3Ok + " 失败=" + mp3Fail);
        System.out.println("图片: 可解码=" + imgOk + " 失败=" + imgFail);
    }
}
