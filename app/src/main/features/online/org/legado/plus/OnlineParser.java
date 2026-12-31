// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.*;
import java.util.concurrent.*;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Pass the source and response to the bundled reader without putting private
 * values in a command line, log, environment variable or intermediate file. */
final class OnlineParser {
    /** Only the reader's own static diagnostics are safe to show on screen. */
    static final class Problem extends IOException {
        private Problem(String message) { super(message); }
    }

    private static final int LIMIT = 16 * 1024 * 1024;

    static Process start(Context c) throws IOException {
        File exe = new File(c.getApplicationInfo().nativeLibraryDir, "libplusreader.so");
        ProcessBuilder builder = new ProcessBuilder(exe.getAbsolutePath(), "online");
        builder.redirectError(new File("/dev/null"));
        builder.environment().clear();
        return builder.start();
    }

    static void write(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(UTF_8);
        if (bytes.length > LIMIT) throw new IOException("书源或页面过大");
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static byte[] exchange(Process child, ScriptHost host,String... fields) throws Exception {
        try (DataOutputStream out=new DataOutputStream(new BufferedOutputStream(child.getOutputStream()));
             DataInputStream in=new DataInputStream(new BufferedInputStream(child.getInputStream()))) {
            for (String field : fields) write(out,field);
            out.flush();
            // A script waits for each reply in its original JS context. It
            // never replays an earlier POST or throws away local variables.
            if(host!=null) for(;;) {
                int size=in.readInt();
                if(size==0) break;
                if(size<0 || size>192*1024) throw new IOException("invalid script frame");
                byte[] event=new byte[size];
                in.readFully(event);
                byte[] reply=host.handle(new JSONObject(new String(event,UTF_8)));
                out.writeInt(reply.length);
                out.write(reply);
                out.flush();
            }
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            for (int n; (n = in.read(buffer)) >= 0;) {
                if (data.size() + n > LIMIT) throw new IOException("解析结果过大");
                data.write(buffer, 0, n);
            }
            return data.toByteArray();
        }
    }

    static JSONObject parse(Context c, String stage, String rawRuleJson, String url, String response)
            throws IOException {
        return parse(c,stage,rawRuleJson,url,response,null);
    }

    static JSONObject parse(Context c, String stage, String rawRuleJson, String url, String response,
            String nextChapter) throws IOException {
        return parse(c,stage,rawRuleJson,url,response,nextChapter,null);
    }

    static JSONObject parse(Context c, String stage, String rawRuleJson, String url, String response,
            String nextChapter, String snapshot) throws IOException {
        return parse(c,stage,rawRuleJson,url,response,nextChapter,snapshot,null);
    }

    static JSONObject parse(Context c, String stage, String rawRuleJson, String url, String response,
            String nextChapter, String snapshot, ScriptHost host) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消解析");
        Process child = start(c);
        // Read and write on a helper so cancelling the request can interrupt
        // even a blocked pipe to a very slow or unresponsive parser.
        String name = nextChapter!=null && "content".equals(stage) ? "contentNext" : stage;
        java.util.ArrayList<String> fields = new java.util.ArrayList<>(6);
        fields.add(host==null ? (snapshot==null ? name : "+"+name) : host.stage(name,snapshot!=null));
        fields.add(rawRuleJson);
        fields.add(url);
        fields.add(response);
        if (snapshot!=null) fields.add(snapshot);
        if (nextChapter!=null) fields.add(nextChapter);
        OnlineRequest.Transfer background=OnlineRequest.background.get();
        FutureTask<byte[]> transfer = new FutureTask<>(() -> {
            if(background!=null) OnlineRequest.background.set(background);
            try { return exchange(child,host,fields.toArray(new String[0])); }
            finally { OnlineRequest.background.remove(); }
        });
        try {
            new Thread(transfer, "online-parser").start();
            byte[] bytes = transfer.get(host==null?15:45, TimeUnit.SECONDS);
            if (!child.waitFor(1, TimeUnit.SECONDS) || child.exitValue() != 0)
                throw new IOException("无法解析书源页面");
            JSONObject result = new JSONObject(new String(bytes, UTF_8));
            if (result.has("problem")) throw new Problem(result.getString("problem"));
            return result;
        } catch (TimeoutException slow) {
            throw new Problem("书源解析超时");
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消解析");
        } catch (ExecutionException error) {
            if(error.getCause() instanceof IOException io) throw io;
            throw new IOException("无法解析书源页面");
        } catch (org.json.JSONException invalid) {
            throw new IOException("无法解析书源页面");
        } finally {
            transfer.cancel(true);
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
