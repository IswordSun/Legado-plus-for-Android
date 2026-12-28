// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

public final class DavEndpointTest {
    private static void reject(String address,boolean allow,String reason) {
        try {
            DavEndpoint.normalize(address,allow);
            throw new AssertionError("accepted "+address);
        } catch(DavEndpoint.Invalid invalid) {
            if(!invalid.reason.equals(reason)) throw new AssertionError(invalid.reason);
        }
    }
    private static void accept(String raw,boolean allow,String expected) {
        String url=DavEndpoint.normalize(raw,allow);
        if(!expected.equals(url) || !url.equals(DavEndpoint.normalize(url,allow)))
            throw new AssertionError(url);
    }
    public static void main(String[] args) {
        for(String host:new String[]{"dav.example.org","localhost","nas.local","192.168.3.2",
                "127.0.0.1","203.0.113.7","[2001:db8::2]"}) {
            String address="http://"+host+":5244/dav";
            reject(address,false,"http_disabled");
            accept(address,true,address+"/");
        }
        reject("HTTP://example.org/path",false,"http_disabled");
        accept(" HTTP://example.org/path ",true,"http://example.org/path/");
        accept("https://dav.example.org",false,"https://dav.example.org/");
        accept("HTTPS://dav.example.org/书库",true,"https://dav.example.org/%E4%B9%A6%E5%BA%93/");
        for(boolean flag:new boolean[]{false,true}) {
            reject("http://user:pass@dav.example.org/",flag,"userinfo");
            reject("https://dav.example.org/dav?a=b",flag,"parameters");
            reject("https://dav.example.org/#section",flag,"parameters");
            reject("ftp://dav.example.org/",flag,"scheme");
            reject("dav.example.org",flag,"scheme");
            for(String bad:new String[]{"http://","http://:80","http://host:65536/",
                    "https://host:0/","https://host:/","http://host/a b","http://host/\r\nCookie:x"})
                reject(bad,flag,"address");
        }
        System.out.println("PASS WebDAV HTTP opt-in, domains, ports, path and invalid input");
    }
}
