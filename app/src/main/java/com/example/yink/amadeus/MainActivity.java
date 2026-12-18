package com.example.yink.amadeus;

/*
 * ============================================================================
 * 文件：MainActivity.java
 * 改动说明（相对于 Yink/Amadeus 原版）：
 *   1. 去掉 Android 自带的 SpeechRecognizer / RecognizerIntent（原版依赖 Google App）；
 *   2. 点击红莉栖改为调用 TencentAsrClient：本地录音 + 腾讯云一句话识别；
 *   3. 识别出的文字仍然交给原来的 Amadeus.responseToInput()，
 *      所以台词、表情动画、字幕逻辑都没有改；
 *   4. 识别语言支持普通话（zh-CN）和日语（ja-JP），可在设置页切换。
 * ============================================================================
 */

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.preference.PreferenceManager;
import android.view.View;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.util.Locale;
import java.util.Random;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";
    private static final int REQUEST_PERMISSION_RECORD_AUDIO = 11302;

    private final VoiceLine[] voiceLines = VoiceLine.Line.getLines();
    private final Random randomgen = new Random();

    private SharedPreferences settings;
    /** 本地录音 + 腾讯云识别的客户端 */
    private TencentAsrClient asrClient;
    /** 防止用户连续点击，导致录音反复启动 */
    private boolean isListening = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        setContentView(R.layout.activity_main);

        ImageView kurisu = (ImageView) findViewById(R.id.imageView_kurisu);
        ImageView subtitlesBackground = (ImageView) findViewById(R.id.imageView_subtitles);
        settings = PreferenceManager.getDefaultSharedPreferences(getApplicationContext());

        // 初始化腾讯云语音识别客户端（只持有 ApplicationContext）
        asrClient = new TencentAsrClient(this);

        final Handler handler = new Handler();

        if (!settings.getBoolean("show_subtitles", false)) {
            subtitlesBackground.setVisibility(View.INVISIBLE);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            ActivityCompat.requestPermissions(MainActivity.this,
                    new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_PERMISSION_RECORD_AUDIO);
        }

        // 进入界面说一句开场白（原版逻辑，未改动）
        Amadeus.speak(voiceLines[VoiceLine.Line.HELLO], MainActivity.this);

        // 长按后自动循环随机说台词（原版逻辑，未改动）
        final Runnable loop = new Runnable() {
            @Override
            public void run() {
                if (Amadeus.isLoop) {
                    Amadeus.speak(voiceLines[randomgen.nextInt(voiceLines.length)], MainActivity.this);
                    handler.postDelayed(this, 5000 + randomgen.nextInt(5) * 1000);
                }
            }
        };

        // 单击红莉栖：开始录音 -> 腾讯云识别
        kurisu.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (Amadeus.isLoop || Amadeus.isSpeaking) {
                    return; // 正在循环播放或正说话时，避免录音和声音互相干扰
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    int permissionCheck = ContextCompat.checkSelfPermission(MainActivity.this,
                            Manifest.permission.RECORD_AUDIO);
                    if (permissionCheck == PackageManager.PERMISSION_GRANTED) {
                        startVoiceInput();
                    } else {
                        // 没给麦克风权限：先请求一次，并按原版习惯说一句台词
                        ActivityCompat.requestPermissions(MainActivity.this,
                                new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_PERMISSION_RECORD_AUDIO);
                        Amadeus.speak(voiceLines[VoiceLine.Line.DAGA_KOTOWARU], MainActivity.this);
                    }
                } else {
                    startVoiceInput();
                }
            }
        });

        // 长按红莉栖：循环播放台词（原版逻辑，未改动）
        kurisu.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                if (!Amadeus.isLoop && !Amadeus.isSpeaking && !asrClient.isBusy()) {
                    handler.post(loop);
                    Amadeus.isLoop = true;
                } else {
                    handler.removeCallbacks(loop);
                    Amadeus.isLoop = false;
                }
                return true;
            }
        });
    }

    /**
     * 开始一次语音输入：录音、调腾讯云、拿回文字。
     */
    private void startVoiceInput() {
        if (isListening || asrClient.isBusy()) {
            return;
        }
        isListening = true;

        asrClient.start(new TencentAsrClient.Callback() {
            @Override
            public void onStatus(final String status) {
                // 例如“正在聆听…”“正在识别…”
                Toast.makeText(MainActivity.this, status, Toast.LENGTH_SHORT).show();
            }

            @Override
            public void onResult(final String text) {
                isListening = false;
                handleRecognizedText(text);
            }

            @Override
            public void onError(final String message) {
                isListening = false;
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    /**
     * 把识别出来的文字交给原来的台词匹配逻辑。
     * 这里等价于原版 RecognitionListener.onResults() 里的后半段处理。
     */
    private void handleRecognizedText(String input) {
        if (input == null) {
            return;
        }
        String trimmed = input.trim();
        if (trimmed.isEmpty()) {
            return;
        }

        // 根据“识别语言”选择对应的字符串资源（zh -> values-zh-rCN，ja -> values-ja）
        Context context = loadRecognitionContext();

        String[] splitInput = trimmed.split("\\s+");

        /* 原版的“助手 打开 xxx”空格分词命令，仅对英文这类有空格分词的语言有意义；
         * 中文/日文没有空格，会自然落到下面的台词匹配分支，不影响台词触发。 */
        if (splitInput.length > 2 && Amadeus.containsKeyword(splitInput[0], context.getString(R.string.assistant))) {
            String cmd = splitInput[1].toLowerCase(Locale.ROOT);
            String[] args = new String[splitInput.length - 2];
            System.arraycopy(splitInput, 2, args, 0, args.length);

            if (Amadeus.containsKeyword(cmd, context.getString(R.string.open))) {
                Amadeus.openApp(args, MainActivity.this);
                return;
            }
        }

        Amadeus.responseToInput(trimmed, context, MainActivity.this);
    }

    /**
     * 根据设置里的“识别语言”返回对应语言资源的 Context。
     * 注意：台词关键词是按“识别语言”来查的（原版就是这么设计的），
     * 所以中文识别会用 values-zh-rCN 里的关键词，日语识别用 values-ja。
     */
    private Context loadRecognitionContext() {
        String recogLang = settings.getString("recognition_lang", "zh-CN");
        if (recogLang == null) {
            recogLang = "zh-CN";
        }
        String lower = recogLang.toLowerCase(Locale.ROOT);
        if (lower.startsWith("zh")) {
            return LangContext.load(getApplicationContext(), "zh-rCN");
        }
        if (lower.startsWith("ja")) {
            return LangContext.load(getApplicationContext(), "ja");
        }
        if (lower.startsWith("en")) {
            return LangContext.load(getApplicationContext(), "en");
        }
        return LangContext.load(getApplicationContext(), lower.split("-")[0]);
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LangContext.wrap(newBase));
    }

    @Override
    protected void onStop() {
        super.onStop();
        Amadeus.isLoop = false;
        // 退到后台时立刻停止录音/识别，避免占用麦克风
        if (asrClient != null) {
            asrClient.cancel();
        }
        isListening = false;
    }

    @Override
    protected void onPause() {
        super.onPause();
        Amadeus.isLoop = false;
    }

    @Override
    protected void onDestroy() {
        if (asrClient != null) {
            asrClient.cancel();
        }
        super.onDestroy();
        if (Amadeus.m != null) {
            Amadeus.m.release();
        }
    }
}