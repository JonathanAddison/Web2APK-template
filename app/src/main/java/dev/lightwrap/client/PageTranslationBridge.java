package dev.lightwrap.client;

import android.app.Activity;
import android.os.SystemClock;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentifier;
import com.google.mlkit.nl.translate.DownloadConditions;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Translates visible text nodes in the current top-level WebView document.
 * Translation models are downloaded on demand and remain outside the APK.
 */
public final class PageTranslationBridge {
    public interface Listener {
        void onTranslationResult(boolean success, String message);
    }

    private final Activity activity;
    private final WebView webView;
    private final Listener listener;
    private LanguageIdentifier languageIdentifier;
    private Translator translator;
    private String targetLanguage;
    private int generation;
    private long requestArmedUntil;

    public PageTranslationBridge(
            @NonNull Activity activity,
            @NonNull WebView webView,
            @NonNull String targetLanguage,
            @NonNull Listener listener
    ) {
        this.activity = activity;
        this.webView = webView;
        this.targetLanguage = targetLanguage;
        this.listener = listener;
    }

    public static boolean isSupportedLanguage(@NonNull String languageTag) {
        return TranslateLanguage.fromLanguageTag(languageTag) != null;
    }

    public void setTargetLanguage(@NonNull String languageTag) {
        if (languageTag.equalsIgnoreCase(targetLanguage)) return;
        targetLanguage = languageTag;
        generation++;
        closeTranslator();
    }

    /** Arms exactly one bridge call after the user taps the native Translate button. */
    public void armForUserGesture() {
        requestArmedUntil = SystemClock.elapsedRealtime() + 5000L;
    }

    @JavascriptInterface
    public void translatePage(String textArrayJson) {
        final String payload = textArrayJson == null ? "[]" : textArrayJson;
        activity.runOnUiThread(() -> {
            if (SystemClock.elapsedRealtime() > requestArmedUntil) return;
            requestArmedUntil = 0L;
            if (payload.length() > 50000) {
                report(false, "حجم متن صفحه برای ترجمه بیش از حد است.");
                return;
            }
            beginTranslation(payload);
        });
    }

    private void beginTranslation(String payload) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        final JSONArray texts;
        try {
            texts = new JSONArray(payload);
        } catch (JSONException error) {
            report(false, "محتوای صفحه قابل خواندن نیست.");
            return;
        }

        if (texts.length() == 0) {
            report(false, "متن قابل ترجمه‌ای در این صفحه پیدا نشد.");
            return;
        }

        StringBuilder sample = new StringBuilder();
        for (int i = 0; i < texts.length() && sample.length() < 200; i++) {
            String value = texts.optString(i, "");
            if (!value.isEmpty()) sample.append(value).append(' ');
        }
        if (sample.length() < 20) {
            report(false, "متن کافی برای تشخیص زبان صفحه وجود ندارد.");
            return;
        }

        final int requestGeneration = ++generation;
        if (languageIdentifier == null) {
            languageIdentifier = LanguageIdentification.getClient();
        }

        languageIdentifier.identifyLanguage(sample.toString())
                .addOnSuccessListener(sourceTag -> {
                    if (requestGeneration != generation) return;
                    if (sourceTag == null || "und".equals(sourceTag)) {
                        report(false, "زبان صفحه به‌طور مطمئن تشخیص داده نشد.");
                        return;
                    }

                    String source = TranslateLanguage.fromLanguageTag(sourceTag);
                    String target = TranslateLanguage.fromLanguageTag(targetLanguage);
                    if (source == null || target == null) {
                        report(false, "زبان مبدأ یا مقصد پشتیبانی نمی‌شود.");
                        return;
                    }
                    if (source.equals(target)) {
                        report(false, "زبان این صفحه با زبان مقصد یکسان است.");
                        return;
                    }

                    closeTranslator();
                    TranslatorOptions options = new TranslatorOptions.Builder()
                            .setSourceLanguage(source)
                            .setTargetLanguage(target)
                            .build();
                    translator = Translation.getClient(options);

                    translator.downloadModelIfNeeded(new DownloadConditions.Builder().build())
                            .addOnSuccessListener(unused -> {
                                if (requestGeneration != generation) return;
                                JSONArray translated = new JSONArray();
                                translateNext(texts, 0, translated, requestGeneration);
                            })
                            .addOnFailureListener(error -> {
                                if (requestGeneration == generation) {
                                    report(false, "دریافت مدل ترجمه ناموفق بود؛ اتصال اینترنت را بررسی کن.");
                                }
                            });
                })
                .addOnFailureListener(error -> {
                    if (requestGeneration == generation) {
                        report(false, "تشخیص زبان صفحه ناموفق بود.");
                    }
                });
    }

    private void translateNext(
            JSONArray texts,
            int index,
            JSONArray translated,
            int requestGeneration
    ) {
        if (requestGeneration != generation) return;
        if (index >= texts.length()) {
            applyTranslations(translated, requestGeneration);
            return;
        }

        String original = texts.optString(index, "");
        if (original.trim().isEmpty()) {
            translated.put(original);
            translateNext(texts, index + 1, translated, requestGeneration);
            return;
        }

        translator.translate(original)
                .addOnSuccessListener(value -> {
                    if (requestGeneration != generation) return;
                    translated.put(value == null ? original : value);
                    translateNext(texts, index + 1, translated, requestGeneration);
                })
                .addOnFailureListener(error -> {
                    if (requestGeneration != generation) return;
                    translated.put(original);
                    translateNext(texts, index + 1, translated, requestGeneration);
                });
    }

    private void applyTranslations(JSONArray translated, int requestGeneration) {
        if (requestGeneration != generation) return;
        String quotedJson = JSONObject.quote(translated.toString());
        String script = "(function(){if(window.__nativeApplyTranslations){"
                + "window.__nativeApplyTranslations(" + quotedJson + ");}})();";
        webView.evaluateJavascript(script, result -> {
            if (requestGeneration == generation) {
                report(true, "ترجمهٔ صفحه انجام شد.");
            }
        });
    }

    private void report(boolean success, String message) {
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) {
                listener.onTranslationResult(success, message);
                Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void closeTranslator() {
        if (translator != null) {
            translator.close();
            translator = null;
        }
    }

    public void cancelPendingTranslation() {
        generation++;
        requestArmedUntil = 0L;
    }

    public void close() {
        generation++;
        closeTranslator();
        if (languageIdentifier != null) {
            languageIdentifier.close();
            languageIdentifier = null;
        }
    }
}
