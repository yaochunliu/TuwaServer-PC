import com.tuwa.pc.data.*;
import java.io.File;

/** 查看官方单词书内嵌插图的尺寸与格式。 */
public class ImgInfo {
    public static void main(String[] a) throws Exception {
        HdFileParser.HdFile h = HdFileParser.parse(new File(a[0]));
        int n = 0;
        for (HdFileParser.HdPoem p : h.getPoems()) {
            for (byte[] img : p.getImages()) {
                if (n++ > 5) return;
                BinTcFileParser.Bitmap b = BinTcFileParser.decodeBitmap(img);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 8; i++) sb.append(String.format("%02X ", img[i]));
                System.out.println("bitmap=" + (b == null ? "null"
                        : b.getWidth() + "x" + b.getHeight()) + "  len=" + img.length + " head=" + sb);
            }
        }
    }
}
