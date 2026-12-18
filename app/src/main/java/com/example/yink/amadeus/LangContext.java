package com.example.yink.amadeus;

/* Solution: http://stackoverflow.com/a/40704077 */

import android.annotation.TargetApi;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;
import android.preference.PreferenceManager;

import java.util.Locale;

public class LangContext extends ContextWrapper {
    public LangContext(Context base) {
        super(base);
    }

    @SuppressWarnings("deprecation")
    public static ContextWrapper wrap(Context context) {
        Configuration config = context.getResources().getConfiguration();

        SharedPreferences settings = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());

        String lang = settings.getString("lang", "zh-rCN"); // 自定义版：首次启动默认简体中文界面
        String[] langArr = lang.split("-");
        Locale locale;
        switch(langArr.length){
            case 3:
                locale = new Locale(langArr[0],langArr[1], langArr[2]);
                break;
            case 2:
                locale = new Locale(langArr[0],langArr[1]);
                break;
            default:
                locale = new Locale(langArr[0]);
                break;
        }

        if (lang.equals("zh-rTW"))
            locale = Locale.TAIWAN;
        else if (lang.equals("zh-rCN"))
            locale = Locale.CHINA;

        Locale.setDefault(locale);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            setSystemLocale(config, locale);
        } else {
            setSystemLocaleLegacy(config, locale);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            context = context.createConfigurationContext(config);
        } else {
            context.getResources().updateConfiguration(config, context.getResources().getDisplayMetrics());
        }
        return new LangContext(context);
    }

    @SuppressWarnings("deprecation")
    public static Context load(Context context, String lang) {
        Configuration config = context.getResources().getConfiguration();

        // 支持 "zh-rCN"、"ja"、"en" 这类资源限定符写法；以前直接 new Locale(lang)
        // 会把 "zh-rCN" 整个当成语言代码，导致中文关键词资源加载不到。
        Locale locale = parseLocale(lang);
        Locale.setDefault(locale);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            setSystemLocale(config, locale);
        } else {
            setSystemLocaleLegacy(config, locale);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            context = context.createConfigurationContext(config);
        } else {
            context.getResources().updateConfiguration(config, context.getResources().getDisplayMetrics());
        }

        return context;
    }

    /**
     * 解析语言字符串：既支持 "zh-rCN"（Android 旧式资源限定符），
     * 也支持 "zh-CN"（BCP-47 写法）和 "ja" 这种只有语言的写法。
     */
    private static Locale parseLocale(String lang) {
        if (lang == null || lang.trim().isEmpty()) {
            return Locale.ENGLISH;
        }
        String[] parts = lang.trim().split("-");
        String language = parts[0];
        String country = "";
        if (parts.length >= 2) {
            String second = parts[1];
            if (second.startsWith("r") && second.length() == 3) {
                country = second.substring(1);        // zh-rCN -> CN
            } else {
                country = second;                     // zh-CN  -> CN
            }
        }
        if (country.isEmpty()) {
            if ("zh".equalsIgnoreCase(language)) {
                return Locale.CHINA;                  // 简体中文资源放在 values-zh-rCN
            }
            return new Locale(language);
        }
        return new Locale(language, country);
    }

    @SuppressWarnings("deprecation")
    private static void setSystemLocaleLegacy(Configuration config, Locale locale){
        config.locale = locale;
    }

    @TargetApi(Build.VERSION_CODES.N)
    private static void setSystemLocale(Configuration config, Locale locale){
        config.setLocale(locale);
    }
}
