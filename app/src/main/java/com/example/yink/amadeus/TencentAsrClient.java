package com.example.yink.amadeus;

/*
 * ============================================================================
 * 文件：TencentAsrClient.java
 * 作用：把原版依赖 Google App（SpeechRecognizer）的语音识别，替换成
 *       “手机本地录音 + 腾讯云一句话识别（SentenceRecognition）”。
 *
 * 为什么选腾讯云：
 *   - 一句话识别接口同时支持普通话（16k_zh）、日语（16k_ja）、英语（16k_en），
 *     正好覆盖“国语普通话 + 日语原版”两种交互需求；
 *   - 走普通 HTTPS POST，不依赖 Google Play 服务，也不需要额外 WebSocket 库。
 *
 * 整体流程（大白话）：
 *   1. 点一下红莉栖 -> 用 AudioRecord 录 16kHz / 16bit / 单声道 PCM；
 *   2. 边录边算音量（RMS），检测到说话开始、停顿约 0.9 秒后自动停录；
 *      最长录 10 秒，防止一直说不停；
 *   3. 把 PCM 用 Base64 编码，连同 SecretId/SecretKey 按腾讯云 TC3-HMAC-SHA256
 *      算法签名，POST 到 https://asr.tencentcloudapi.com/；
 *   4. 解析返回 JSON 里的 Response.Result 文本，回调给 MainActivity，
 *      后续仍然交给原来的 Amadeus.responseToInput() 去匹配台词。
 *
 * 注意：SecretId / SecretKey 保存在 App 的 SharedPreferences 里（设置页填写），
 *      不会写死在源码里。建议在腾讯云控制台创建一个只有语音识别权限的子账号密钥。
 * ============================================================================
 */

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.util.Base64;
import android.util.Log;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class TencentAsrClient {

    private static final String TAG = "TencentAsrClient";

    /* ------------------------ 录音参数（16k / 16bit / 单声道） ------------------------ */
    private static final int SAMPLE_RATE = 16000;                  // 采样率 16kHz
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int FRAME_BYTES = 640;                    // 20ms 一帧：16000 * 0.02 * 2 字节 = 640

    /* ------------------------ 语音活动检测（VAD）参数 ------------------------ */
    private static final int MAX_RECORD_MS = 10000;                // 一次最多录 10 秒
    private static final int NO_SPEECH_TIMEOUT_MS = 6000;          // 6 秒内没人说话就放弃
    private static final int SILENCE_TIMEOUT_MS = 900;             // 说完后静音 0.9 秒自动结束
    private static final int MIN_VOICE_MS = 250;                   // 至少要有 0.25 秒声音才算有效
    private static final int MIN_RMS_THRESHOLD = 550;              // 判定为“在说话”的最低音量阈值

    /* ------------------------ 腾讯云一句话识别固定参数 ------------------------ */
    private static final String HOST = "asr.tencentcloudapi.com";
    private static final String SERVICE = "asr";
    private static final String ACTION = "SentenceRecognition";
    private static final String VERSION = "2019-06-14";

    /** 回调接口：所有回调都会切回主线程（UI 线程）执行。 */
    public interface Callback {
        /** 状态提示，例如“正在聆听…”“正在识别…”，可以直接拿去 Toast。 */
        void onStatus(String status);

        /** 识别成功，返回一段识别出的文字。 */
        void onResult(String text);

        /** 识别失败，返回给用户看的中文原因。 */
        void onError(String message);
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** 是否正在聆听/识别中（避免用户连点导致多个录音线程同时跑）。 */
    private volatile boolean busy = false;
    /** 是否被取消（Activity 退出时置位）。 */
    private volatile boolean cancelled = false;
    /** 当前录音对象，取消时要从其他线程 release 它。 */
    private volatile AudioRecord audioRecord;
    /** 当前 HTTP 连接，取消时断开。 */
    private volatile HttpURLConnection activeConnection;
    /** 后台工作线程。 */
    private Thread workerThread;

    public TencentAsrClient(Context context) {
        // 统一持有 ApplicationContext，避免保存 Activity 引用导致内存泄漏
        this.appContext = context.getApplicationContext();
    }

    public boolean isBusy() {
        return busy;
    }

    /**
     * 开始一次“录音 -> 云端识别”的完整流程。
     * 本方法可以在主线程调用，内部会自己开后台线程。
     */
    public void start(final Callback callback) {
        if (busy) {
            Log.d(TAG, "start() ignored: already busy");
            return;
        }

        final SharedPreferences settings = PreferenceManager.getDefaultSharedPreferences(appContext);
        final String secretId = settings.getString("tencent_secret_id", "").trim();
        final String secretKey = settings.getString("tencent_secret_key", "").trim();
        final String recogLang = settings.getString("recognition_lang", "zh-CN");

        // 没填密钥就不录音了，直接告诉用户去哪儿填
        if (secretId.isEmpty() || secretKey.isEmpty()) {
            postError(callback, "还没有配置腾讯云语音识别密钥，请点左上角图标进入设置填写 SecretId / SecretKey");
            return;
        }

        final String engine = engineForLanguage(recogLang);
        busy = true;
        cancelled = false;

        workerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    postStatus(callback, "正在聆听…");
                    byte[] pcm = recordUntilSilence(callback);
                    if (cancelled) {
                        return;
                    }
                    if (pcm == null || pcm.length < FRAME_BYTES) {
                        postError(callback, "没有听清楚，请再点一下红莉栖说一次");
                        return;
                    }

                    postStatus(callback, "正在识别…");
                    String text = recognizePcm(pcm, engine, secretId, secretKey);
                    if (cancelled) {
                        return;
                    }
                    if (text == null || text.trim().isEmpty()) {
                        postError(callback, "没识别出内容，请再说一次");
                        return;
                    }
                    postResult(callback, text.trim());
                } catch (NoSpeechException e) {
                    if (!cancelled) {
                        postError(callback, e.getMessage());
                    }
                } catch (Exception e) {
                    Log.e(TAG, "recognize failed", e);
                    if (!cancelled) {
                        postError(callback, friendlyError(e));
                    }
                } finally {
                    releaseRecorder();
                    releaseConnection();
                    busy = false;
                }
            }
        }, "TencentAsrWorker");
        workerThread.start();
    }

    /** 取消当前识别（Activity onStop/onDestroy 调用）。 */
    public void cancel() {
        cancelled = true;
        releaseRecorder();
        releaseConnection();
        Thread t = workerThread;
        if (t != null) {
            t.interrupt();
        }
    }

    /* ========================================================================
     * 第一部分：录音 + 简单的能量 VAD
     * ======================================================================== */

    /** 内部异常：用来把“长时间没检测到说话声”这类提示带到上层。 */
    private static class NoSpeechException extends Exception {
        NoSpeechException(String message) {
            super(message);
        }
    }

    /**
     * 录音直到检测到“说完停顿”或超时。
     * @return 录到的 PCM 字节数组；被取消时返回 null。
     */
    private byte[] recordUntilSilence(Callback callback) throws Exception {
        // 录音前再检查一次麦克风权限，避免权限被撤销后直接构造 AudioRecord 崩溃
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("没有麦克风权限，请允许使用麦克风后再试");
        }

        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        if (minBuf <= 0) {
            throw new IllegalStateException("设备不支持 16kHz 单声道 PCM 录音");
        }
        int bufSize = Math.max(minBuf, FRAME_BYTES * 4);

        AudioRecord recorder = new AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufSize);
        audioRecord = recorder;

        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            releaseRecorder();
            throw new IllegalStateException("录音初始化失败（检查麦克风权限或是否被其他应用占用）");
        }

        ByteArrayOutputStream pcmOut = new ByteArrayOutputStream();
        byte[] frame = new byte[FRAME_BYTES];
        byte[] readBuf = new byte[FRAME_BYTES];

        boolean speechStarted = false;
        long speechStartMs = 0;
        long lastVoiceMs = 0;
        long startMs = System.currentTimeMillis();
        int noiseRms = 0;

        try {
            recorder.startRecording();

            while (!cancelled) {
                int n = recorder.read(readBuf, 0, FRAME_BYTES);
                if (n <= 0) {
                    // 偶尔读到 0，稍等一点继续；连续出错超过上限由外层超时兜底
                    Thread.sleep(10);
                    continue;
                }

                // 把这一帧复制进累计缓冲区
                System.arraycopy(readBuf, 0, frame, 0, n);
                pcmOut.write(frame, 0, n);

                long elapsed = System.currentTimeMillis() - startMs;
                int rms = computeRms(readBuf, n);

                if (!speechStarted) {
                    // 还没开始说话：用一个稍微动态的阈值，避免安静环境噪声误触发
                    int threshold = Math.max(MIN_RMS_THRESHOLD, noiseRms + 220);
                    if (rms > threshold) {
                        speechStarted = true;
                        speechStartMs = elapsed;
                        lastVoiceMs = elapsed;
                    } else {
                        // 平滑更新环境噪声基线
                        noiseRms = (noiseRms == 0) ? rms : (noiseRms * 7 + rms) / 8;
                    }
                    if (elapsed >= NO_SPEECH_TIMEOUT_MS) {
                        throw new NoSpeechException("没有检测到说话声，请靠近麦克风再试一次");
                    }
                } else {
                    if (rms > Math.max(MIN_RMS_THRESHOLD / 2, noiseRms + 120)) {
                        lastVoiceMs = elapsed;
                    }
                    // 至少说了一小段，而且已经静音足够久 -> 判定说完了
                    if (elapsed - speechStartMs >= MIN_VOICE_MS && elapsed - lastVoiceMs >= SILENCE_TIMEOUT_MS) {
                        break;
                    }
                }

                if (elapsed >= MAX_RECORD_MS) {
                    break;
                }
            }
        } finally {
            stopAndRelease(recorder);
        }

        if (cancelled) {
            return null;
        }
        return pcmOut.toByteArray();
    }

    /** 计算一帧 PCM16LE 数据的均方根音量。 */
    private static int computeRms(byte[] data, int len) {
        int samples = len / 2;
        if (samples <= 0) {
            return 0;
        }
        double sum = 0;
        for (int i = 0; i + 1 < len; i += 2) {
            // AudioRecord 输出是小端序 16 位有符号整数
            int lo = data[i] & 0xFF;
            int hi = data[i + 1];
            short sample = (short) ((hi << 8) | lo);
            sum += (double) sample * sample;
        }
        return (int) Math.sqrt(sum / samples);
    }

    private void stopAndRelease(AudioRecord recorder) {
        try {
            if (recorder.getState() == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop();
            }
        } catch (Exception ignored) {
        }
        try {
            recorder.release();
        } catch (Exception ignored) {
        }
        if (audioRecord == recorder) {
            audioRecord = null;
        }
    }

    private void releaseRecorder() {
        AudioRecord r = audioRecord;
        if (r != null) {
            stopAndRelease(r);
        }
    }

    private void releaseConnection() {
        HttpURLConnection c = activeConnection;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
            if (activeConnection == c) {
                activeConnection = null;
            }
        }
    }

    /* ========================================================================
     * 第二部分：腾讯云一句话识别请求 + TC3-HMAC-SHA256 签名
     * ======================================================================== */

    /**
     * 根据设置里的识别语言选择腾讯云引擎模型：
     *   zh-CN -> 16k_zh（普通话）
     *   ja-JP -> 16k_ja（日语）
     *   en-US -> 16k_en（英语）
     */
    static String engineForLanguage(String lang) {
        String lower = (lang == null) ? "" : lang.toLowerCase(Locale.ROOT);
        if (lower.startsWith("ja")) {
            return "16k_ja";
        }
        if (lower.startsWith("en")) {
            return "16k_en";
        }
        return "16k_zh";
    }

    /**
     * 调用腾讯云一句话识别，返回识别文本。
     * 接口文档：https://cloud.tencent.com/document/product/1093/35646
     */
    private String recognizePcm(byte[] pcm, String engine, String secretId, String secretKey) throws Exception {
        // 1) 拼请求体 JSON
        JSONObject req = new JSONObject();
        req.put("ProjectId", 0);
        req.put("SubServiceType", 2);
        req.put("EngSerViceType", engine);
        req.put("SourceType", 1);              // 1 = 直接上传语音数据
        req.put("VoiceFormat", "pcm");         // 我们录的就是裸 PCM
        req.put("Data", Base64.encodeToString(pcm, Base64.NO_WRAP));
        req.put("DataLen", pcm.length);        // 注意：这是未 Base64 前的字节数
        req.put("WordInfo", 0);
        String payload = req.toString();

        // 2) 生成 TC3 签名
        long timestamp = System.currentTimeMillis() / 1000L;
        String authorization = buildAuthorization(secretId, secretKey, payload, timestamp);

        // 3) 发 HTTPS POST
        URL url = new URL("https://" + HOST + "/");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        activeConnection = conn;
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        conn.setDoOutput(true);
        conn.setDoInput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("X-TC-Action", ACTION);
        conn.setRequestProperty("X-TC-Version", VERSION);
        conn.setRequestProperty("X-TC-Timestamp", String.valueOf(timestamp));
        conn.setRequestProperty("Authorization", authorization);

        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(body.length);

        OutputStream os = conn.getOutputStream();
        os.write(body);
        os.flush();
        os.close();

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
        String respText = readAll(is);

        if (code != 200) {
            throw new IllegalStateException("语音识别服务返回 HTTP " + code + "：" + shorten(respText));
        }

        // 4) 解析响应
        JSONObject root = new JSONObject(respText);
        JSONObject response = root.optJSONObject("Response");
        if (response == null) {
            throw new IllegalStateException("语音识别响应格式异常：" + shorten(respText));
        }

        if (response.has("Error")) {
            JSONObject error = response.optJSONObject("Error");
            String errCode = error != null ? error.optString("Code", "") : "";
            String errMsg = error != null ? error.optString("Message", "") : "";
            throw new IllegalStateException("语音识别失败[" + errCode + "]：" + errMsg);
        }

        return response.optString("Result", "");
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        is.close();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * 按腾讯云 TC3-HMAC-SHA256 生成 Authorization 头。
     *
     * 大白话步骤：
     *   1. 把“方法 + 路径 + 查询串 + 参与签名的头 + 头名列表 + 请求体哈希”拼成规范请求串；
     *   2. 再拼上算法名、时间戳、日期/服务/tc3_request，得到待签串；
     *   3. 用 SecretKey 逐层做 HMAC-SHA256（先加 TC3 前缀和日期，再加服务名，再加 tc3_request）；
     *   4. 最后对“待签串”做 HMAC，转成十六进制就是 Signature。
     */
    private static String buildAuthorization(String secretId, String secretKey, String payload, long timestamp) throws Exception {
        String date = utcDate(timestamp);

        // ---- 步骤 1：规范请求串 CanonicalRequest ----
        String contentType = "application/json; charset=utf-8";
        // 参与签名的头按名称 ASCII 排序，名称小写，值去掉首尾空格；
        // 腾讯云官方示例一句话识别只签 content-type 和 host 两个头，这里保持一致
        String canonicalHeaders =
                "content-type:" + contentType + "\n" +
                "host:" + HOST + "\n";
        String signedHeaders = "content-type;host";

        String hashedPayload = sha256Hex(payload.getBytes(StandardCharsets.UTF_8));
        String canonicalRequest =
                "POST\n" +                         // HTTPRequestMethod
                "/\n" +                            // CanonicalURI
                "\n" +                             // CanonicalQueryString（POST 为空）
                canonicalHeaders + "\n" +          // 注意：canonicalHeaders 末尾已有一个 \n，这里再加一个空行
                signedHeaders + "\n" +
                hashedPayload;

        // ---- 步骤 2：待签串 StringToSign ----
        String credentialScope = date + "/" + SERVICE + "/tc3_request";
        String stringToSign =
                "TC3-HMAC-SHA256\n" +
                timestamp + "\n" +
                credentialScope + "\n" +
                sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        // ---- 步骤 3：逐层派生签名密钥 ----
        byte[] secretDate = hmacSha256(("TC3" + secretKey).getBytes(StandardCharsets.UTF_8), date);
        byte[] secretService = hmacSha256(secretDate, SERVICE);
        byte[] secretSigning = hmacSha256(secretService, "tc3_request");
        String signature = bytesToHex(hmacSha256(secretSigning, stringToSign));

        // ---- 步骤 4：拼 Authorization ----
        return "TC3-HMAC-SHA256 Credential=" + secretId + "/" + credentialScope +
                ", SignedHeaders=" + signedHeaders +
                ", Signature=" + signature;
    }

    private static String utcDate(long timestampSeconds) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(new Date(timestampSeconds * 1000L));
    }

    private static byte[] hmacSha256(byte[] key, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return bytesToHex(md.digest(data));
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static String shorten(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    private static String friendlyError(Exception e) {
        String msg = e.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            msg = e.getClass().getSimpleName();
        }
        return "语音识别出错：" + msg;
    }

    /* ========================================================================
     * 回调切回主线程的小工具
     * ======================================================================== */

    private void postStatus(final Callback callback, final String status) {
        if (callback == null) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                callback.onStatus(status);
            }
        });
    }

    private void postResult(final Callback callback, final String text) {
        if (callback == null) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                callback.onResult(text);
            }
        });
    }

    private void postError(final Callback callback, final String message) {
        if (callback == null) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                callback.onError(message);
            }
        });
    }
}
