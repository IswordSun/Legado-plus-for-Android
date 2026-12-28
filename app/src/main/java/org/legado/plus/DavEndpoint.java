// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.net.URI;
import java.util.Locale;

/** Only WebDAV can opt into HTTP. Never infer the transport from a host or DNS result. */
final class DavEndpoint {
    static final String DISABLED="此地址使用 HTTP，请先打开「允许 HTTP」或改用 HTTPS";
    static final class Invalid extends IllegalArgumentException {
        final String reason;
        Invalid(String reason,String hint) { super(hint); this.reason=reason; }
    }

    static String normalize(String raw,boolean allowHttp) {
        String s=raw.trim();
        URI u;
        try { u=URI.create(s); }
        catch(IllegalArgumentException malformed) { throw invalid(); }
        String scheme=u.getScheme();
        if(!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
            throw new Invalid("scheme","请填写以 https:// 或 http:// 开头的完整 WebDAV 地址");
        if(u.getRawUserInfo()!=null)
            throw new Invalid("userinfo","请将账号和密码填入各自的输入框，不要写在地址中");
        if(u.getRawQuery()!=null || u.getRawFragment()!=null)
            throw new Invalid("parameters","请填写 WebDAV 目录地址，去掉问号参数和 # 片段");
        if(u.getHost()==null || u.getHost().isEmpty() || u.getRawAuthority().endsWith(":") ||
                u.getPort()>65535 || u.getPort()==0 || u.getRawPath()==null ||
                u.normalize().getRawPath().contains("..")) throw invalid();
        if("http".equalsIgnoreCase(scheme) && !allowHttp)
            throw new Invalid("http_disabled",DISABLED);
        String url=scheme.toLowerCase(Locale.ROOT)+u.normalize().toASCIIString().substring(scheme.length());
        return url.endsWith("/") ? url : url+"/";
    }
    private static Invalid invalid() {
        return new Invalid("address","请检查 WebDAV 域名、端口和目录，地址中不能有空格");
    }
}
