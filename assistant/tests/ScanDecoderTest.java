package org.legado.companion;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;

/** Host-side camera frame regression. No emulator, camera permission or network required. */
public final class ScanDecoderTest {
    public static void main(String[] args) throws Exception {
        String key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        for (String fragment : new String[]{"00012345", "read1." + key, "input1." + key}) {
            rotated("http://192.168.0.7:18642/#" + fragment);
        }
        System.out.println("QR decoding passed: 24 rotated frames, 6 blank frames");
        for (String filename : args) checkKindleFrame(filename);
    }

    private static void rotated(String link) throws Exception {
        BitMatrix matrix = new QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 312, 312,
                Collections.singletonMap(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M));
        ScanDecoder decoder = new ScanDecoder();
        for (int width : new int[]{640, 480}) {
            int height = 1120 - width;
            int stride = width + 32;
            int offset = 7;
            ByteBuffer y = ByteBuffer.allocateDirect(offset + stride * (height - 1) + width);
            y.position(offset);
            if (decoder.read(y, width, height, stride) != null)
                throw new AssertionError("blank frame");
            for (int turn = 0; turn < 4; turn++) {
                for (int row = 0; row < height; row++) {
                    for (int col = 0; col < width; col++) {
                        int u = col - (width - matrix.getWidth()) / 2;
                        int v = row - (height - matrix.getHeight()) / 2;
                        boolean dark = u >= 0 && v >= 0 && u < matrix.getWidth()
                                && v < matrix.getHeight() && matrix.get(u, v);
                        y.put(offset + row * stride + col, (byte) (dark ? 24 : 216));
                    }
                }
                y.position(offset);
                if (!link.equals(decoder.read(y, width, height, stride)))
                    throw new AssertionError("QR frame " + width + " at " + turn);
                matrix.rotate90();
            }
        }
    }

    private static void checkKindleFrame(String filename) throws Exception {
        ScanDecoder decoder = new ScanDecoder();
        // Optional ephemeral PGM captured by the isolated Kindle UI test.
        // Exercise the actual matrix and layout. Never print the PIN.
        try (java.io.BufferedInputStream in = new java.io.BufferedInputStream(
                Files.newInputStream(Paths.get(filename)))) {
            if (!"P5".equals(line(in))) throw new AssertionError("not a binary PGM");
            String[] dim = line(in).split(" ");
            int w = Integer.parseInt(dim[0]), h = Integer.parseInt(dim[1]);
            if (!"255".equals(line(in)) || w < 1 || h < 1 || w > 4096 || h > 4096)
                throw new AssertionError("unexpected frame");
            byte[] pixels = new byte[w*h];
            new java.io.DataInputStream(in).readFully(pixels);
            String raw = decoder.read(ByteBuffer.wrap(pixels), w, h, w);
            if (raw == null) throw new AssertionError("pairing QR not visible");
            Pairing.parse(raw, true);
            System.out.println("Kindle pairing frame decoded: " + w + "x" + h);
        }
    }

    private static String line(java.io.InputStream in) throws Exception {
        StringBuilder value = new StringBuilder();
        for (int c; (c = in.read()) != -1 && value.length() < 30;) {
            if (c == '\n') return value.toString();
            value.append((char)c);
        }
        throw new AssertionError("invalid header");
    }
}
