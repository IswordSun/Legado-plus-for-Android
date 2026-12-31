package org.legado.companion;

import java.util.Arrays;
import java.util.Base64;

public final class PairingTest {
    private static void reject(Runnable operation) {
        try { operation.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("unsafe input accepted");
    }
    public static void main(String[] args) {
        String local = "http://127.0.0.1:4460/#00001234";
        Pairing.parse(local,true);
        reject(() -> Pairing.parse(local,false));
        byte[] key = new byte[32];
        Arrays.fill(key, (byte)0xf9);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(key);
        String reading = "http://127.0.0.1:4460/#read1." + secret;
        Pairing pair = Pairing.parse(reading, true);
        if (pair.pin != null || pair.input || !Arrays.equals(pair.key, key) ||
                !"http://127.0.0.1:4460".equals(pair.endpoint)) throw new AssertionError();
        String input = reading.replace("read1", "input1");
        Pairing typing = Pairing.parse(input, true);
        if (typing.pin != null || !typing.input || !Arrays.equals(typing.key,key) ||
                Pairing.parse(local,true).input) throw new AssertionError();
        reject(() -> Pairing.parse(input, false));
        reject(() -> Pairing.parse(input + "=", true));
        reject(() -> Pairing.parse(input.replace(secret, "00001234"), true));
        reject(() -> Pairing.parse(input.replace("input1","input"), true));
        reject(() -> Pairing.parse(input + "#12345678", true));
        reject(() -> Pairing.parse(reading,false));
        reject(() -> Pairing.parse(reading + "=", true));
        reject(() -> Pairing.parse(reading.replace("read1", "read2"), true));
        reject(() -> Pairing.parse(reading.replace(secret, "00001234"), true));
        reject(() -> Pairing.parse(reading.substring(0,reading.length() - 1) + "B", true));
        for (String address : new String[]{"192.168.0.7","172.16.2.4","172.31.255.254","10.0.0.4"}) {
            String url = "http://"+address+":33102/#00001234";
            if (!"00001234".equals(Pairing.parse(url,false).pin)) throw new AssertionError();
            Pairing.parse(reading.replace("127.0.0.1", address), false);
            Pairing.parse(input.replace("127.0.0.1", address), false);
            reject(() -> Pairing.parse(url,true));
        }
        for (String endpoint : new String[]{"172.15.0.2:5000","172.32.0.2:5000","169.254.169.254:6000",
                "192.168.1.333:4444","10.2.3.4:65536","010.2.3.4:5000","10.0.0.1:22",
                "10.0.0.1:4000/test","10.0.0.1:4000@fake.invalid","router.local:4000"})
            reject(() -> Pairing.parse("http://"+endpoint+"/#01234567",false));
        String host="login.example.invalid";
        Pairing.checkTarget("https://"+host+"/a?x=1",host,true);
        for (String url : new String[]{"https://"+host+"@evil.invalid","http://"+host,"javascript:void(0)",
                "https://evil.invalid/"+host, "https://"+host+"\\@evil.invalid","https://"+host+":8080"})
            reject(() -> Pairing.checkTarget(url,host,false));
        reject(() -> Pairing.checkTarget("https://other.invalid","other.invalid",true));
        if (!Pairing.sameLoginSite("https://"+host+"/account/确认?request=one#done",host) ||
                !Pairing.sameLoginSite("https://localhost:38102/me","localhost:38102"))
            throw new AssertionError("same-site login rejected");
        for (String url : new String[]{null, "http://"+host, "https://"+host+":3001/",
                "https://"+host+"@external.invalid", "https://user@"+host,
                "https://"+host+".other.invalid", "https://"+host+"\\@other.invalid",
                "https://"+host+"%2Fother.invalid", "https://other.invalid/?next="+host,
                "https://sub."+host, "intent://"+host, "data:text/html,test", "javascript:void(0)",
                "file:///example", "content://"+host, "//"+host})
            if (Pairing.sameLoginSite(url,host)) throw new AssertionError("foreign login allowed");
        System.out.println("Pairing isolation, LAN address and website checks passed");
    }
}
