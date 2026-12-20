import com.tuwa.pc.data.*;
import java.io.File;
import java.util.*;

/** 验证新生成器：单词类 HD 生成后能正确回读（文本/图片/音频齐全）。 */
public class VerifyGen {
    public static void main(String[] a) throws Exception {
        File out = new File("D:/tuwawork/test-gen-word.hd");

        // 造一个 220x120 的 1bpp 位图当插图
        int w = 220, hgt = 120;
        byte[] pixels = new byte[w * hgt];
        Arrays.fill(pixels, (byte) 0xFF);
        byte[] img = TcFileGenerator.packBitmap1bpp(pixels);

        // 造两个假 MP3（明文帧同步）
        byte[] audio = new byte[64];
        audio[0] = (byte) 0xFF; audio[1] = (byte) 0xFB; audio[2] = 0x40; audio[3] = (byte) 0xC0;
        byte[] exAudio = new byte[64];
        exAudio[0] = (byte) 0xFF; exAudio[1] = (byte) 0xFB; exAudio[2] = 0x10; exAudio[3] = (byte) 0xC0;

        List<HdFileGenerator.PoemItem> items = new ArrayList<HdFileGenerator.PoemItem>();
        items.add(HdFileGenerator.PoemItem.word("ability", "ə'bɪləti", "能力；才能",
                "He has the ability to do the work.", "他有做这项工作的能力。", img, audio, exAudio));
        items.add(HdFileGenerator.PoemItem.word("brave", "breɪv", "勇敢的", "", "", null, audio, null));

        int id = HdFileGenerator.INSTANCE.generate(out, "测试单词书", items);
        System.out.println("生成 fileId=" + id + " size=" + out.length());

        HdFileParser.HdFile h = HdFileParser.parse(out);
        System.out.println("回读 poems=" + h.getTotalPoems() + " images=" + h.getImages().size());
        for (HdFileParser.HdPoem p : h.getPoems()) {
            System.out.println("  word=" + p.getWord() + " phoneticBytes=" + java.util.Arrays.toString(p.getPhonetic().getBytes("UTF-8")) + " phonetic=" + p.getPhonetic()
                    + " meaning=" + p.getMeaning() + " type=" + p.getContentType());
            System.out.println("    exEn=" + p.getExampleEn() + " exCn=" + p.getExampleCn());
            System.out.println("    images=" + p.getImages().size() + " audioRefs=" + p.audioRefs().size());
            for (HdFileParser.HdPoem.AudioRef r : p.audioRefs()) {
                byte[] b = h.audioBlock(r.getOffset(), r.getSize());
                String head = b == null ? "null" : String.format("%02X %02X %02X %02X", b[0], b[1], b[2], b[3]);
                System.out.println("      " + r.getKind() + " len=" + b.length + " head=" + head);
            }
        }

        // 诗句类往返
        File out2 = new File("D:/tuwawork/test-gen-poem.hd");
        List<HdFileGenerator.PoemItem> poems = new ArrayList<HdFileGenerator.PoemItem>();
        poems.add(new HdFileGenerator.PoemItem("静夜思", "李白", "唐", "床前明月光", img, audio));
        int id2 = HdFileGenerator.INSTANCE.generate(out2, "测试诗书", poems);
        HdFileParser.HdFile h2 = HdFileParser.parse(out2);
        System.out.println("诗文类: id=" + id2 + " poems=" + h2.getTotalPoems()
                + " images=" + h2.getImages().size());
        HdFileParser.HdPoem p0 = h2.getPoems().get(0);
        System.out.println("  title=" + p0.getTitle() + " author=" + p0.getAuthor()
                + " dynasty=" + p0.getDynasty() + " text=" + p0.getPoemText()
                + " audioRefs=" + p0.audioRefs().size());
    }
}
