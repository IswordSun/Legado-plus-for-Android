// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.net.URI;
import java.net.URLDecoder;

/** Only the address and a single-use pairing code are accepted from the QR. */
final class BoxAddress {
    final String address, pair;
    private BoxAddress(String host,int port,String pair) {
        this.address=host+":"+port;
        this.pair=pair;
    }

    static BoxAddress parse(String value,boolean lab) {
        if(value==null || value.length()>1024) return null;
        String raw=value.trim();
        try {
            URI uri=new URI(raw.contains("://") ? raw : "http://"+raw);
            if(!"http".equals(uri.getScheme()) || uri.getRawUserInfo()!=null || uri.getHost()==null) return null;
            if(uri.getRawFragment()!=null || (!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))) return null;
            String host=uri.getHost();
            if(!host.matches("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")) return null;
            int port=uri.getPort();
            if(!uri.getRawAuthority().equals(host+(port<0?"":":"+port))) return null;
            if(port<0) port=9527;
            if(port<1 || port>65535) return null;
            String[] parts=host.split("\\.");
            for(String part:parts) if(Integer.parseInt(part)>255) return null;
            int b=Integer.parseInt(parts[1]);
            boolean local=parts[0].equals("10") || (parts[0].equals("172") && b>=16 && b<=31)
                    || (parts[0].equals("192") && b==168);
            if(lab ? !host.equals("127.0.0.1") : !local) return null;
            String pair="";
            if(uri.getRawQuery()!=null) for(String arg:uri.getRawQuery().split("&")) {
                if(!arg.startsWith("pair=")) return null;
                if(!pair.isEmpty()) return null;
                pair=URLDecoder.decode(arg.substring(5),"UTF-8");
                if(!pair.matches("[A-Za-z0-9_-]{1,256}")) return null;
            }
            return new BoxAddress(host,port,pair);
        } catch(Exception malformed) { return null; }
    }
}
