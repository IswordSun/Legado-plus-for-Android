package org.legado.companion;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Match the Kindle's protocol framing without a device, network or website. */
public final class ReadingFrameTest {
    private static void reject(Pairing pair, byte[] packet) {
        try { ReadingFrame.response(pair, packet); }
        catch (GeneralSecurityException expected) { return; }
        throw new AssertionError("invalid response accepted");
    }

    private static void checkRequest(byte[] key, String channel, byte[] packet, String expected)
            throws Exception {
        Cipher receiver = Cipher.getInstance("AES/GCM/NoPadding");
        receiver.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, packet, 0, 12));
        receiver.updateAAD(("kl-" + channel + "-request-v1").getBytes(StandardCharsets.UTF_8));
        if (!Arrays.equals(expected.getBytes(StandardCharsets.UTF_8),
                receiver.doFinal(packet, 12, packet.length - 12))) throw new AssertionError();
    }

    private static void checkChannel(Pairing pair, Pairing other, String channel) throws Exception {
        String text = "测试数据";
        byte[] plain = text.getBytes(StandardCharsets.UTF_8);
        byte[] sent = ReadingFrame.request(pair, plain, plain.length);
        if (Arrays.equals(ReadingFrame.request(pair, plain, plain.length), sent)) throw new AssertionError();
        reject(pair, sent);
        checkRequest(pair.key, channel, sent, text);
        byte[] ack = new byte[plain.length + 28];
        Cipher sender = Cipher.getInstance("AES/GCM/NoPadding");
        sender.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(pair.key, "AES"), new GCMParameterSpec(128, ack, 0, 12));
        sender.updateAAD(("kl-" + channel + "-response-v1").getBytes(StandardCharsets.UTF_8));
        sender.doFinal(plain, 0, plain.length, ack, 12);
        if (!Arrays.equals(plain, ReadingFrame.response(pair, ack))) throw new AssertionError();
        reject(other, ack); // Same key but different channel.
        reject(pair, Arrays.copyOf(ack, 20));
        ack[12] ^= 1;
        reject(pair, ack);
    }

    public static void main(String[] args) throws Exception {
        if (!"书山聚合".equals(InputForm.caption(" 📚️　书山聚合 ")) ||
                !"A+书源".equals(InputForm.caption("A+书源")) ||
                !InputForm.caption("📚").isEmpty()) throw new AssertionError("source caption");
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        Pairing read = Pairing.parse("http://127.0.0.1:5432/#read1." + secret, true);
        Pairing input = Pairing.parse("http://127.0.0.1:5432/#input1." + secret, true);
        checkChannel(read, input, "reading");
        checkChannel(input, read, "input");
        InputForm.checkSource("📚书山聚合", "01234abc");
        for (String name : new String[]{"", " ", "测试\n站点", "a\u202eb", "\u2029"}) {
            try { InputForm.checkSource(name,"01234abc"); throw new AssertionError(); }
            catch (IllegalArgumentException expected) {}
        }
        try { InputForm.checkSource("书山聚合", "1234567g"); throw new AssertionError(); }
        catch (IllegalArgumentException expected) {}
        String wide = new String(new char[341]).replace('\0', '书') + "1";
        String special = new String(new char[1024]).replace('\0', '\\');
        if (!InputForm.valid(wide) || !InputForm.valid(special)) throw new AssertionError();
        InputForm.seal(input, special, special, false);
        for (String invalid : new String[]{"", "\t", "\u3000", "a\nb", "\u0000", "\ud800", wide + "2"}) {
            if (InputForm.valid(invalid)) throw new AssertionError();
            try { InputForm.seal(input, "user", invalid, false); throw new AssertionError(); }
            catch (IllegalArgumentException expected) {}
        }
        try { InputForm.seal(read, "user", "test", false); throw new AssertionError(); }
        catch (IllegalArgumentException expected) {}
        byte[] fill = InputForm.seal(input, "书友📚", "\"\\a", false);
        checkRequest(input.key, "input", fill,
                "{\"op\":\"fill\",\"seq\":2,\"account\":\"书友📚\",\"password\":\"\\\"\\\\a\"}");
        checkRequest(input.key, "input", InputForm.seal(input, "demo", "test", true),
                "{\"op\":\"login\",\"seq\":2,\"account\":\"demo\",\"password\":\"test\"}");
        System.out.println("Reading/input frame isolation, responses and one-time form encoding passed");
    }
}
