package com.example.yink.amadeus;

import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.preference.Preference;
import android.preference.PreferenceFragment;
import android.preference.PreferenceManager;
import androidx.annotation.RequiresApi;

/**
 * Created by Yink on 05.03.2017.
 *
 * 改动：增加腾讯云 SecretId / SecretKey 两个设置项的摘要提示
 * （只显示“已配置/未配置”，不把密钥原文显示在设置列表里）。
 */
@RequiresApi(api = Build.VERSION_CODES.HONEYCOMB)
public class SettingsFragment extends PreferenceFragment {
    SharedPreferences sharedPreferences;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        addPreferencesFromResource(R.xml.preferences);

        bindSecretSummary("tencent_secret_id",
                "已配置 SecretId（点击可修改）",
                "未配置（必填）");
        bindSecretSummary("tencent_secret_key",
                "已配置 SecretKey（点击可修改）",
                "未配置（必填）");
    }

    private void bindSecretSummary(final String key, final String configuredText, final String missingText) {
        final Preference pref = findPreference(key);
        if (pref == null || getActivity() == null) {
            return;
        }
        sharedPreferences = PreferenceManager.getDefaultSharedPreferences(
                getActivity().getApplicationContext());
        String current = sharedPreferences.getString(key, "");
        pref.setSummary((current == null || current.trim().isEmpty()) ? missingText : configuredText);

        pref.setOnPreferenceChangeListener(new Preference.OnPreferenceChangeListener() {
            @Override
            public boolean onPreferenceChange(Preference preference, Object newValue) {
                String value = (newValue == null) ? "" : newValue.toString().trim();
                preference.setSummary(value.isEmpty() ? missingText : configuredText);
                return true;
            }
        });
    }
}