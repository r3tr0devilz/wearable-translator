package dev.wearabletranslator;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.EncodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Draws and reads QR codes. */
final class Qr {
    private Qr() {}

    /** One text per row, with 1 for dark and 0 for light. The page adds the white border. */
    static List<String> rows(String text) {
        try {
            BitMatrix code = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, Map.of(EncodeHintType.MARGIN, 0));
            List<String> rows = new ArrayList<>();
            for (int y = 0; y < code.getHeight(); y++) {
                StringBuilder row = new StringBuilder();
                for (int x = 0; x < code.getWidth(); x++) row.append(code.get(x, y) ? '1' : '0');
                rows.add(row.toString());
            }
            return rows;
        } catch (WriterException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** The text in a camera picture, or null. `picture` starts with one brightness byte per pixel. */
    static String read(byte[] picture, int width, int height) {
        LuminanceSource light = new PlanarYUVLuminanceSource(picture, width, height, 0, 0, width, height, false);
        try {
            return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(light)),
                    Map.of(DecodeHintType.TRY_HARDER, true)).getText();
        } catch (ReaderException e) {
            return null;
        }
    }
}
