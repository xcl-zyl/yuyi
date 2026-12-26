import com.yaling.yuyi.phone.PhonePrefs;
import com.yaling.yuyi.phone.YuyiProtocol;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class YuyiRegressionTest {

    private static int passed = 0;
    private static int failed = 0;

    @FunctionalInterface
    interface TestCase {
        void run() throws Exception;
    }

    private static void runTest(String name, TestCase tc) {
        try {
            tc.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("[FAIL] " + name + " -> " + t.getClass().getSimpleName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        System.out.println("=== Yuyi Security & Reliability Regression Suite ===");

        // --- T1: Transparent LAN AES-256-GCM framing ---
        runTest("T1.1 Watch<->Phone AesGcmFrameIO bidirectional encrypted JSON + binary stream", () -> {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            byte[] sampleAudio = new byte[12345];
            new SecureRandom().nextBytes(sampleAudio);

            try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                ExecutorService ex = Executors.newFixedThreadPool(2);
                Future<Socket> fAccept = ex.submit(ss::accept);
                Socket cliSock = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
                Socket srvSock = fAccept.get(5, TimeUnit.SECONDS);

                com.yaling.yuyi.watch.YuyiProtocol.FrameIO watchIo =
                        new com.yaling.yuyi.watch.YuyiProtocol.AesGcmFrameIO(
                                new DataInputStream(cliSock.getInputStream()),
                                new DataOutputStream(cliSock.getOutputStream()),
                                key, true);
                YuyiProtocol.FrameIO phoneIo =
                        new YuyiProtocol.AesGcmFrameIO(
                                new DataInputStream(srvSock.getInputStream()),
                                new DataOutputStream(srvSock.getOutputStream()),
                                key, false);

                Future<Boolean> serverTask = ex.submit(() -> {
                    YuyiProtocol.Frame f1 = phoneIo.readFrame();
                    assertTrue(f1.type == YuyiProtocol.FRAME_HELLO_REQ, "Server expected HELLO_REQ");
                    assertTrue("tok123".equals(f1.asJson().optString("lan_token")), "Token mismatch");
                    phoneIo.writeJson(YuyiProtocol.FRAME_HELLO_RESP, new JSONObject().put("ok", true));

                    YuyiProtocol.Frame f2 = phoneIo.readFrame();
                    assertTrue(f2.type == YuyiProtocol.FRAME_CHUNK_DATA, "Server expected CHUNK_DATA");
                    assertTrue(Arrays.equals(sampleAudio, f2.payload), "Decrypted audio bytes mismatch");
                    return true;
                });

                watchIo.writeJson(com.yaling.yuyi.watch.YuyiProtocol.FRAME_HELLO_REQ,
                        new JSONObject().put("lan_token", "tok123"));
                com.yaling.yuyi.watch.YuyiProtocol.Frame resp = watchIo.readFrame();
                assertTrue(resp.type == com.yaling.yuyi.watch.YuyiProtocol.FRAME_HELLO_RESP
                        && resp.asJson().optBoolean("ok", false), "Watch expected ok=true HELLO_RESP");
                watchIo.writeBytes(com.yaling.yuyi.watch.YuyiProtocol.FRAME_CHUNK_DATA, sampleAudio, 0, sampleAudio.length);

                assertTrue(serverTask.get(5, TimeUnit.SECONDS), "Server task completed");
                cliSock.close();
                srvSock.close();
                ex.shutdown();
            }
        });

        runTest("T1.2 AesGcmFrameIO rejects 1-bit tamper, replay, and plaintext injection", () -> {
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            com.yaling.yuyi.watch.YuyiProtocol.AesGcmFrameIO writer =
                    new com.yaling.yuyi.watch.YuyiProtocol.AesGcmFrameIO(
                            new DataInputStream(new ByteArrayInputStream(new byte[0])),
                            new DataOutputStream(raw), key, true);
            writer.writeJson(com.yaling.yuyi.watch.YuyiProtocol.FRAME_HELLO_REQ, new JSONObject().put("x", 1));
            writer.writeJson(com.yaling.yuyi.watch.YuyiProtocol.FRAME_CHUNK_META, new JSONObject().put("x", 2));
            byte[] frameBytes = raw.toByteArray();

            YuyiProtocol.AesGcmFrameIO readerOk = new YuyiProtocol.AesGcmFrameIO(
                    new DataInputStream(new ByteArrayInputStream(frameBytes)),
                    new DataOutputStream(new ByteArrayOutputStream()), key, false);
            assertTrue(readerOk.readFrame().type == YuyiProtocol.FRAME_HELLO_REQ, "First valid frame ok");

            byte[] tampered = frameBytes.clone();
            tampered[tampered.length - 5] ^= 0x01;
            YuyiProtocol.AesGcmFrameIO readerTamper = new YuyiProtocol.AesGcmFrameIO(
                    new DataInputStream(new ByteArrayInputStream(tampered)),
                    new DataOutputStream(new ByteArrayOutputStream()), key, false);
            readerTamper.readFrame();
            boolean tamperRejected = false;
            try {
                readerTamper.readFrame();
            } catch (Exception expected) {
                tamperRejected = true;
            }
            assertTrue(tamperRejected, "Tampered ciphertext MUST be rejected");

            int firstFrameLen = 5 + ((frameBytes[1] & 0xff) << 24 | (frameBytes[2] & 0xff) << 16
                    | (frameBytes[3] & 0xff) << 8 | (frameBytes[4] & 0xff));
            ByteArrayOutputStream replayBuf = new ByteArrayOutputStream();
            replayBuf.write(frameBytes, 0, firstFrameLen);
            replayBuf.write(frameBytes, 0, firstFrameLen);
            YuyiProtocol.AesGcmFrameIO readerReplay = new YuyiProtocol.AesGcmFrameIO(
                    new DataInputStream(new ByteArrayInputStream(replayBuf.toByteArray())),
                    new DataOutputStream(new ByteArrayOutputStream()), key, false);
            readerReplay.readFrame();
            boolean replayRejected = false;
            try {
                readerReplay.readFrame();
            } catch (Exception expected) {
                replayRejected = true;
            }
            assertTrue(replayRejected, "Replayed sequence frame MUST be rejected");

            ByteArrayOutputStream plainBuf = new ByteArrayOutputStream();
            YuyiProtocol.writeJson(new DataOutputStream(plainBuf), YuyiProtocol.FRAME_HELLO_REQ, new JSONObject());
            YuyiProtocol.AesGcmFrameIO readerPlain = new YuyiProtocol.AesGcmFrameIO(
                    new DataInputStream(new ByteArrayInputStream(plainBuf.toByteArray())),
                    new DataOutputStream(new ByteArrayOutputStream()), key, false);
            boolean plainRejected = false;
            try {
                readerPlain.readFrame();
            } catch (Exception expected) {
                plainRejected = true;
            }
            assertTrue(plainRejected, "Plaintext frame injection MUST be rejected");
        });

        // --- T2: Reliable storage, validation & bound ACK ---
        runTest("T2.1 Path traversal & invalid chunk_id strictly rejected", () -> {
            File tmpDir = Files.createTempDirectory("yuyi_path_test").toFile();
            try {
                String[] badIds = {"", "short", "../evil_12345", "a/b/c_12345", "a\\b_123456", "id with space", "id.with.dot"};
                for (String bad : badIds) {
                    assertTrue(!YuyiProtocol.isValidChunkId(bad), "Invalid chunk_id must fail: " + bad);
                    boolean threw = false;
                    try {
                        YuyiProtocol.resolveSafeChunkFile(tmpDir, bad, ".m4a");
                    } catch (SecurityException se) {
                        threw = true;
                    }
                    assertTrue(threw, "resolveSafeChunkFile must throw for: " + bad);
                }
                File safe = YuyiProtocol.resolveSafeChunkFile(tmpDir, "yuyi_20261226_100000_abcd", ".m4a");
                assertTrue(safe.getName().equals("yuyi_20261226_100000_abcd.m4a"), "Keeps clean <chunkId>.m4a name");
                assertTrue(safe.getCanonicalPath().startsWith(tmpDir.getCanonicalPath() + File.separator), "Safe path inside baseDir");
            } finally {
                tmpDir.delete();
            }
        });

        runTest("T2.2 Empty or malformed SHA-256 strictly rejected", () -> {
            assertTrue(!YuyiProtocol.isValidSha256Hex(""), "Empty SHA must fail");
            assertTrue(!YuyiProtocol.isValidSha256Hex(null), "Null SHA must fail");
            assertTrue(!YuyiProtocol.isValidSha256Hex("abc123"), "Short SHA must fail");
            assertTrue(!YuyiProtocol.isValidSha256Hex("g".repeat(64)), "Non-hex SHA must fail");
            assertTrue(YuyiProtocol.isValidSha256Hex("a0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde"), "Valid 64-hex SHA must pass");
        });

        runTest("T2.3 Watch verifyBoundAck strictly requires matching (chunk_id, sha256, size)", () -> {
            String cid = "yuyi_20261226_101500_1234";
            String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
            long sz = 40960L;

            Method m = com.yaling.yuyi.watch.WatchSyncManager.class.getDeclaredMethod(
                    "verifyBoundAck", JSONObject.class, String.class, String.class, long.class);
            m.setAccessible(true);

            assertTrue((Boolean) m.invoke(null, new JSONObject().put("chunk_id", cid).put("sha256", sha).put("size", sz), cid, sha, sz), "Exact match");
            assertTrue(!(Boolean) m.invoke(null, new JSONObject().put("chunk_id", "yuyi_other_9999").put("sha256", sha).put("size", sz), cid, sha, sz), "Wrong chunk_id");
            assertTrue(!(Boolean) m.invoke(null, new JSONObject().put("chunk_id", cid).put("sha256", "").put("size", sz), cid, sha, sz), "Empty sha256");
            assertTrue(!(Boolean) m.invoke(null, new JSONObject().put("chunk_id", cid).put("sha256", sha).put("size", sz - 1), cid, sha, sz), "Wrong size");
            assertTrue(!(Boolean) m.invoke(null, new JSONObject().put("chunk_id", cid), cid, sha, sz), "Missing sha256 & size");
        });

        runTest("T2.4 Phone atomicCommitFile commits cleanly and preserves original on failure", () -> {
            File tmpDir = Files.createTempDirectory("yuyi_atomic_test").toFile();
            try {
                Method atomic = com.yaling.yuyi.phone.PhoneSyncService.class.getDeclaredMethod(
                        "atomicCommitFile", File.class, File.class);
                atomic.setAccessible(true);

                File part = new File(tmpDir, "c1.m4a.part");
                File fin = new File(tmpDir, "c1.m4a");
                try (FileOutputStream fos = new FileOutputStream(fin)) { fos.write("OLD_VALID_AUDIO".getBytes(StandardCharsets.UTF_8)); }
                try (FileOutputStream fos = new FileOutputStream(part)) { fos.write("NEW_VALID_AUDIO".getBytes(StandardCharsets.UTF_8)); }

                assertTrue((Boolean) atomic.invoke(null, part, fin), "Atomic replace should succeed");
                assertTrue(!part.exists(), "Part file moved");
                assertTrue(!new File(tmpDir, "c1.m4a.bak").exists(), "Backup cleaned up");
                assertTrue("NEW_VALID_AUDIO".equals(new String(Files.readAllBytes(fin.toPath()), StandardCharsets.UTF_8)),
                        "New content committed");

                assertTrue(!(Boolean) atomic.invoke(null, new File(tmpDir, "missing.part"), fin), "Missing part returns false");
                assertTrue("NEW_VALID_AUDIO".equals(new String(Files.readAllBytes(fin.toPath()), StandardCharsets.UTF_8)),
                        "Existing file preserved on failure");
            } finally {
                File[] files = tmpDir.listFiles();
                if (files != null) {
                    for (File f : files) f.delete();
                }
                tmpDir.delete();
            }
        });

        // --- T3: Dual toggles, key isolation, blank OSS defaults & preset switch ---
        runTest("T3.1 Default toggles: auto local ASR ON, auto cloud summary OFF, filling Key keeps cloud OFF", () -> {
            PhonePrefs prefs = createInMemoryPhonePrefs();
            assertTrue(prefs.isAutoLocalAsrEnabled(), "auto_local_asr default ON");
            assertTrue(!prefs.isAutoCloudAnalyzeEnabled(), "auto_cloud_analyze default OFF");

            prefs.saveTextAnalyzerConfig(PhonePrefs.PROTO_OPENAI, "https://api.deepseek.com/v1", "sk-test", "deepseek-chat");
            assertTrue(!prefs.isAutoCloudAnalyzeEnabled(), "Filling API key must NOT turn auto_cloud_analyze ON");

            prefs.setAutoCloudAnalyzeEnabled(true);
            assertTrue(prefs.isAutoCloudAnalyzeEnabled(), "User can freely toggle auto_cloud_analyze ON");
            prefs.saveTextAnalyzerConfig(PhonePrefs.PROTO_OPENAI, "https://api.openai.com/v1", "sk-2", "gpt-4o-mini");
            assertTrue(prefs.isAutoCloudAnalyzeEnabled(), "Changing own endpoint does NOT unexpectedly kill user toggle");
        });

        runTest("T3.2 Zero cross-mode silent key reuse (text/cloud ASR/multimodal/chat isolated)", () -> {
            PhonePrefs prefs = createInMemoryPhonePrefs();
            prefs.saveTextAnalyzerConfig(PhonePrefs.PROTO_OPENAI, "https://ark.cn-beijing.volces.com/api/v3", "sk-ark-text", "deepseek-v3");
            assertTrue(prefs.getAsrConfig().apiKey.isEmpty(), "Cloud ASR must NOT reuse text key");
            assertTrue(prefs.getMultimodalConfig().apiKey.isEmpty(), "Multimodal must NOT reuse text key");

            PhonePrefs prefs2 = createInMemoryPhonePrefs();
            prefs2.saveMultimodalConfig(PhonePrefs.PROTO_GEMINI, "https://generativelanguage.googleapis.com/v1beta", "mm-key", "gemini-2.5-flash");
            assertTrue(prefs2.getChatConfig().apiKey.isEmpty(), "Chat sharing text analyzer must NOT fall back to multimodal key");
        });

        runTest("T3.3 Open-source default model configs are strictly blank and not ready", () -> {
            PhonePrefs prefs = createInMemoryPhonePrefs();
            PhonePrefs.ModelConfig[] cfgs = {
                    prefs.getAsrConfig(),
                    prefs.getTextAnalyzerConfig(),
                    prefs.getMultimodalConfig()
            };
            for (PhonePrefs.ModelConfig c : cfgs) {
                assertTrue(c.baseUrl.isEmpty(), "Default baseUrl must be empty");
                assertTrue(c.apiKey.isEmpty(), "Default apiKey must be empty");
                assertTrue(c.model.isEmpty(), "Default model must be empty");
                assertTrue(!c.isReady(), "Default config must not be ready");
            }
            prefs.setChatSharingAnalyzer(false);
            PhonePrefs.ModelConfig chatCfg = prefs.getChatConfig();
            assertTrue(chatCfg.baseUrl.isEmpty() && chatCfg.apiKey.isEmpty() && chatCfg.model.isEmpty(),
                    "Standalone chat default config must be empty");
        });

        runTest("T3.4 shouldClearKeyOnPresetSwitch clears stale key across different vendor hosts", () -> {
            assertTrue(PhonePrefs.shouldClearKeyOnPresetSwitch(
                    "https://api.deepseek.com/v1", "sk-deepseek", "https://api.openai.com/v1"),
                    "Different vendor host must clear key");
            assertTrue(PhonePrefs.shouldClearKeyOnPresetSwitch(
                    "http://192.168.1.10:11434/v1", "sk-local", "http://192.168.1.10:8000/v1"),
                    "Different port on same host must clear key");
            assertTrue(!PhonePrefs.shouldClearKeyOnPresetSwitch(
                    "https://api.openai.com/v1", "sk-openai", "https://API.OPENAI.COM/v1/"),
                    "Same host:port must preserve key");
            assertTrue(!PhonePrefs.shouldClearKeyOnPresetSwitch(
                    "https://api.deepseek.com/v1", "", "https://api.openai.com/v1"),
                    "Empty key needs no clear");
            assertTrue(!PhonePrefs.shouldClearKeyOnPresetSwitch(
                    "", "sk-draft", "https://api.openai.com/v1"),
                    "Blank old URL should not wipe freshly typed key");
        });

        System.out.println("====================================================");
        System.out.println("TOTAL: " + (passed + failed) + " | PASSED: " + passed + " | FAILED: " + failed);
        if (failed > 0) System.exit(1);
    }

    private static PhonePrefs createInMemoryPhonePrefs() {
        final Map<String, Object> store = new HashMap<>();
        final android.content.SharedPreferences.Editor editor = (android.content.SharedPreferences.Editor) Proxy.newProxyInstance(
                YuyiRegressionTest.class.getClassLoader(),
                new Class[]{android.content.SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("putString".equals(m) || "putBoolean".equals(m) || "putInt".equals(m) || "putLong".equals(m) || "putFloat".equals(m)) {
                        store.put((String) args[0], args[1]);
                        return proxy;
                    } else if ("remove".equals(m)) {
                        store.remove((String) args[0]);
                        return proxy;
                    } else if ("clear".equals(m)) {
                        store.clear();
                        return proxy;
                    } else if ("commit".equals(m)) {
                        return Boolean.TRUE;
                    }
                    return null;
                });

        final android.content.SharedPreferences sp = (android.content.SharedPreferences) Proxy.newProxyInstance(
                YuyiRegressionTest.class.getClassLoader(),
                new Class[]{android.content.SharedPreferences.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("edit".equals(m)) return editor;
                    if ("contains".equals(m)) return store.containsKey((String) args[0]);
                    if ("getString".equals(m)) return store.containsKey(args[0]) ? store.get(args[0]) : args[1];
                    if ("getBoolean".equals(m)) return store.containsKey(args[0]) ? store.get(args[0]) : args[1];
                    if ("getInt".equals(m)) return store.containsKey(args[0]) ? store.get(args[0]) : args[1];
                    if ("getLong".equals(m)) return store.containsKey(args[0]) ? store.get(args[0]) : args[1];
                    if ("getFloat".equals(m)) return store.containsKey(args[0]) ? store.get(args[0]) : args[1];
                    if ("getAll".equals(m)) return store;
                    return null;
                });

        return new PhonePrefs(sp);
    }
}
