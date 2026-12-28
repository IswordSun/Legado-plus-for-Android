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

    private static byte[] exchange(Process child, String... fields) throws IOException {
        try (DataOutputStream out = new DataOutputStream(child.getOutputStream())) {
            for (String field : fields) {
                byte[] bytes = field.getBytes(UTF_8);
                if (bytes.length > LIMIT) throw new IOException("书源或页面过大");
                out.writeInt(bytes.length);
                out.write(bytes);
            }
        }
        try (InputStream in = child.getInputStream()) {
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
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消解析");
        File exe = new File(c.getApplicationInfo().nativeLibraryDir, "libplusreader.so");
        ProcessBuilder builder = new ProcessBuilder(exe.getAbsolutePath(), "online");
        builder.redirectError(new File("/dev/null"));
        builder.environment().clear();
        Process child = builder.start();
        // Read and write on a helper so cancelling the request can interrupt
        // even a blocked pipe to a very slow or unresponsive parser.
        FutureTask<byte[]> transfer = new FutureTask<>(() -> exchange(child, stage, rawRuleJson, url, response));
        try {
            new Thread(transfer, "online-parser").start();
            byte[] bytes = transfer.get(15, TimeUnit.SECONDS);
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
        } catch (ExecutionException | org.json.JSONException invalid) {
            throw new IOException("无法解析书源页面");
        } finally {
            transfer.cancel(true);
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
