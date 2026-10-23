import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Map;

/** Decodes the QR code in each PNG given on the command line and prints its text. */
public class QrDecode {
    public static void main(String[] args) throws Exception {
        MultiFormatReader reader = new MultiFormatReader();
        reader.setHints(Map.of(DecodeHintType.POSSIBLE_FORMATS, java.util.List.of(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER, true));
        for (String path : args) {
            BufferedImage img = ImageIO.read(new File(path));
            int w = img.getWidth(), h = img.getHeight();
            byte[] lum = new byte[w * h];
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int rgb = img.getRGB(x, y);
                lum[y * w + x] = (byte) (((rgb >> 16 & 0xff) + (rgb >> 8 & 0xff) * 2 + (rgb & 0xff)) / 4);
            }
            try {
                System.out.println(reader.decodeWithState(new BinaryBitmap(new HybridBinarizer(new PlanarYUVLuminanceSource(lum, w, h, 0, 0, w, h, false)))).getText());
            } catch (NotFoundException e) {
                System.err.println("no QR in " + path);
            } finally { reader.reset(); }
        }
    }
}
