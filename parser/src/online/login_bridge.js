// SPDX-License-Identifier: AGPL-3.0-only
// This closure sees only fresh, in-memory state for the current attempt.
// Neither a previous session nor response cookies are exposed to a rule.
((source, java, pending, rpc, response) => {
    let fields = Object.create(null);
    const put = (key, value) => {
        if (typeof key === 'string' && value !== undefined) {
            fields[key] = String(value);
            return true;
        }
        if (typeof key === 'string') {
            try {key = JSON.parse(key);} catch (_) {return false;}
        }
        if (!key || typeof key !== "object" || Array.isArray(key)) return false;
        for (const name of Object.keys(key)) fields[name] = String(key[name]);
        return true;
    };
    source.putLoginInfo = source.putLoginInfoMap = put;
    source.getLoginInfo = () => Object.keys(fields).length ? JSON.stringify(fields) : null;
    source.removeLoginInfo = () => { fields = Object.create(null); return true; };
    source.getLoginInfoMap = () => ({
        get: key => fields[String(key)] ?? '', set: put, put, save: () => true,
        containsKey: key => Object.prototype.hasOwnProperty.call(fields, key),
        toJSON: () => fields
    });
    source.putLoginHeader = value => {
        if (typeof value === 'string') {
            const raw = value.trim();
            if (!raw || raw.length > 8192 || /[\r\n]/.test(raw)) return false;
            try { value = JSON.parse(raw); } catch (_) { value = null; }
            if (!value || typeof value !== "object") {
                pending.headers = {};
                pending.opaque = raw;
                return true;
            }
        }
        if (!value || typeof value !== 'object' || Array.isArray(value)) return false;
        pending.headers = value;
        pending.opaque = "";
        return true;
    };
    source.removeLoginHeader = () => { pending.headers = {}; pending.opaque = ""; return true; };
    source.getLoginHeader = () => pending.opaque || (Object.keys(pending.headers).length ? JSON.stringify(pending.headers) : null);
    source.getLoginHeaderMap = () => {
        if (pending.opaque) return null;
        const map = JSON.parse(source.getLoginHeader());
        if (!map) return null;
        const has = key => Object.prototype.hasOwnProperty.call(map, key);
        return Object.defineProperties(map, {
            get: {value: key => has(key) ? map[key] : null}, containsKey: {value: has}
        });
    };
    const vars = Object.assign(Object.create(null), pending.vars);
    source.getVariable = (key = '') => vars[String(key)] ?? '';
    source.setVariable = (key, value) => {
        if (value === undefined) {value = key; key = '';}
        vars[String(key)] = String(value);
        return true;
    };
    source.refreshExplore = () => false;
    java.put = source.setVariable;
    java.get = source.getVariable;
    if (rpc) {
        const call = data => JSON.parse(rpc(JSON.stringify(data)));
        response(java, (method,url,body,headers) =>
            call({method,url,body,headers,login:pending.headers}), source.getVariable);
        java.ajax = url => java.connect(url).body();
        java.getVerificationCode = () => call({prompt:true}).code;
    }
    return () => JSON.stringify({headers:pending.headers,opaque:pending.opaque || "",vars});
})
