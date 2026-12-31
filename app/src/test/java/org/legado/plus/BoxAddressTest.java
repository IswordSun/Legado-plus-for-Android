// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

public final class BoxAddressTest {
    public static void main(String[] args) {
        check("192.168.0.9",false,"192.168.0.9:9527","");
        check("http://172.16.1.2:1234/?pair=abc123D456ef",false,"172.16.1.2:1234","abc123D456ef");
        check("10.4.5.6:65535",false,"10.4.5.6:65535","");
        check("127.0.0.1:19521",true,"127.0.0.1:19521","");
        for(String bad:new String[]{"192.168.1.2","localhost","127.0.0.2","[::1]"})
            if(BoxAddress.parse(bad,true)!=null) throw new AssertionError(bad);
        for(String bad:new String[]{"","0.0.0.0","127.0.0.1:9527","172.32.1.2","172.15.1.2",
                "192.168.1.256","192.168.01.2","http://10.1.2.3@192.168.0.1",
                "https://10.1.2.3","10.1.2.3:0","10.1.2.3:65536","10.1.2.3:",
                "10.1.2.3/?pair=x&pair=y","10.1.2.3/?pair=x%0a","192.168.0.9.example.org",
                "https://example.org","file:///tmp/test","10.0.0.1:9527/#12345678"})
            if(BoxAddress.parse(bad,false)!=null) throw new AssertionError(bad);
        System.out.println("PASS LegadoBox LAN addresses, QR codes, source separation and lab isolation");
    }

    private static void check(String text,boolean lab,String expected,String pair) {
        BoxAddress parsed=BoxAddress.parse(text,lab);
        if(parsed==null || !parsed.address.equals(expected) || !parsed.pair.equals(pair))
            throw new AssertionError(text);
    }
}
