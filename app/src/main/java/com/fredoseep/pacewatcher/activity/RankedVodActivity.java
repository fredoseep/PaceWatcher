package com.fredoseep.pacewatcher.activity;

import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.view.ViewConfiguration;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.JavaScriptReplyProxy;

import java.util.Collections;

import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RankedVodActivity extends AppCompatActivity {
    public static final String EXTRA_VOD_URL = "vod_url";
    public static final String EXTRA_MARKERS = "markers";
    private static final long PROGRESS_SAVE_INTERVAL_MS = 5_000L;
    private static final long GLITCH_DROP_GUARD_THRESHOLD_MS = 15_000L;
    private static final long GLITCH_NEAR_ZERO_MS = 2_000L;
    private static final int CONFIRM_RESTART_POLLS = 4;

    private final TreeSet<Long> markersMs = new TreeSet<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService saveExecutor = Executors.newSingleThreadExecutor();
    private WebView webView;
    private MatchMarkerBar markerBar;
    private TextView status;
    private LinearLayout overlay;
    private View touchShield;
    private JavaScriptReplyProxy speedProxy;
    private boolean speedHeld;
    private final Runnable hideControls = () -> {
        if (overlay != null) overlay.setVisibility(View.GONE);
    };
    private final Runnable startDoubleSpeed = () -> {
        if (speedProxy == null) {
            Toast.makeText(this, "当前 Twitch 播放器未开放倍速控制", Toast.LENGTH_SHORT).show();
            return;
        }
        speedHeld = true;
        speedProxy.postMessage("2");
        handler.removeCallbacks(hideControls);
        status.setText("2× 快进中");
        overlay.setVisibility(View.VISIBLE);
    };
    private boolean playerReady;
    private boolean hasPlayed;
    private boolean initialPositionApplied;
    private String videoId;
    private long initialPositionMs;
    private long lastSavedPositionMs = -1;
    private long pendingSeekMs = -1;
    private long pendingSeekAt;
    private long positionMs;
    private long durationMs;
    private int suspiciousZeroPolls;
    private long lastSuspiciousMs = -1;
    private final Runnable periodicSave = new Runnable() {
        @Override public void run() {
            savePositionAsync();
            handler.postDelayed(this, PROGRESS_SAVE_INTERVAL_MS);
        }
    };
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (webView == null) return;
            webView.evaluateJavascript("(function(){if(!window.matchPlayer||!window.matchReady)return null;if(window.lockHighestQuality&&Date.now()-window.lastQualityCheck>5000){window.lastQualityCheck=Date.now();window.lockHighestQuality();}return JSON.stringify({p:window.matchPlayer.getCurrentTime(),d:window.matchPlayer.getDuration(),paused:window.matchPlayer.isPaused()});})()", value -> {
                try {
                    if (value != null && !"null".equals(value)) {
                        String json = new JSONArray("[" + value + "]").getString(0);
                        JSONObject progress = new JSONObject(json);
                        double p = progress.optDouble("p", 0);
                        double d = progress.optDouble("d", 0);
                        boolean paused = progress.optBoolean("paused", true);
                        if (Double.isFinite(p) && Double.isFinite(d) && d > 0) {
                            playerReady = true;
                            if (!paused) hasPlayed = true;
                            if (hasPlayed && touchShield != null) touchShield.setVisibility(View.VISIBLE);
                            durationMs = (long) (d * 1000);
                            if (!initialPositionApplied) {
                                initialPositionApplied = true;
                                positionMs = Math.min(initialPositionMs, durationMs);
                                if (positionMs > 0 && Math.abs((long) (p * 1000) - positionMs) > 5000) {
                                    seekTo(positionMs);
                                }
                            } else {
                                long reportedMs = Math.max(0, (long) (p * 1000));
                                if (pendingSeekMs >= 0) {
                                    suspiciousZeroPolls = 0;
                                    lastSuspiciousMs = -1;
                                    if (Math.abs(reportedMs - pendingSeekMs) <= 2000) {
                                        pendingSeekMs = -1;
                                        positionMs = reportedMs;
                                    } else if (android.os.SystemClock.elapsedRealtime() - pendingSeekAt >= 8000) {
                                        pendingSeekMs = -1;
                                        positionMs = reportedMs;
                                    } // Twitch 尚未完成 seek：保留拖动目标，避免旧位置覆盖它。
                                } else if (positionMs > GLITCH_DROP_GUARD_THRESHOLD_MS && reportedMs <= GLITCH_NEAR_ZERO_MS) {
                                    // 防止 Twitch 播放器偶发回退到 0 覆盖已保存进度：需连续播放推进确认后才采信。
                                    if (!paused && reportedMs > 0 && reportedMs > lastSuspiciousMs) {
                                        suspiciousZeroPolls++;
                                        lastSuspiciousMs = reportedMs;
                                        if (suspiciousZeroPolls >= CONFIRM_RESTART_POLLS) {
                                            suspiciousZeroPolls = 0;
                                            lastSuspiciousMs = -1;
                                            positionMs = reportedMs;
                                        }
                                    } else {
                                        suspiciousZeroPolls = 0;
                                        lastSuspiciousMs = reportedMs;
                                    }
                                } else {
                                    suspiciousZeroPolls = 0;
                                    lastSuspiciousMs = -1;
                                    positionMs = reportedMs;
                                }
                            }
                            markerBar.update(positionMs, durationMs);
                            status.setText(format(positionMs) + " / " + format(durationMs));
                        }
                    }
                } catch (Exception ignored) { }
            });
            handler.postDelayed(this, 500);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        videoId = parseTwitchVideoId(getIntent().getStringExtra(EXTRA_VOD_URL));
        if (videoId == null) {
            TextView error = new TextView(this);
            error.setText("此链接不是可识别的 Twitch 回放地址");
            setContentView(error);
            return;
        }
        try {
            JSONArray points = new JSONArray(getIntent().getStringExtra(EXTRA_MARKERS));
            for (int i = 0; i < points.length(); i++) {
                long pointMs = points.optLong(i, -1);
                if (pointMs >= 0) markersMs.add(pointMs);
            }
        } catch (Exception ignored) { }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);
        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setMediaPlaybackRequiresUserGesture(false);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                savePositionSync();
                Toast.makeText(RankedVodActivity.this, "Twitch 播放器异常，已保存当前播放进度", Toast.LENGTH_SHORT).show();
                if (webView != null) {
                    webView.destroy();
                    webView = null;
                }
                finish();
                return true;
            }
        });
        installSpeedBridge(); // 必须在网页及 Twitch 子 frame 加载前安装
        root.addView(webView, new FrameLayout.LayoutParams(-1, -1));
        // 视频主体由透明层接收触摸；底部留给 Twitch 原生进度条与设置。
        touchShield = new View(this);
        FrameLayout.LayoutParams shieldParams = new FrameLayout.LayoutParams(-1, -1);
        shieldParams.bottomMargin = dp(80);
        root.addView(touchShield, shieldParams);
        GestureDetector doubleTapDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                handler.removeCallbacks(startDoubleSpeed);
                if (speedHeld) return true;
                int width = touchShield.getWidth();
                if (width <= 0) return true;
                if (e.getX() < width / 2f) {
                    seekTo(positionMs - 10_000L);
                    status.setText("−10 秒  (" + format(positionMs) + " / " + format(durationMs) + ")");
                } else {
                    seekTo(positionMs + 10_000L);
                    status.setText("+10 秒  (" + format(positionMs) + " / " + format(durationMs) + ")");
                }
                showControls();
                return true;
            }
        });
        touchShield.setOnTouchListener((v, event) -> {
            doubleTapDetector.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    showControls();
                    handler.postDelayed(startDoubleSpeed, ViewConfiguration.getLongPressTimeout());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    handler.removeCallbacks(startDoubleSpeed);
                    if (speedHeld) {
                        speedHeld = false;
                        if (speedProxy != null) speedProxy.postMessage("restore");
                        showControls();
                    }
                    return true;
                default:
                    return true;
            }
        });
        // 首次播放前允许点击 Twitch 自带的中央播放按钮。
        touchShield.setVisibility(View.GONE);
        webView.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) showControls();
            return false;
        });

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(dp(12), dp(4), dp(12), dp(8));
        overlay.setBackgroundColor(Color.argb(110, 0, 0, 0));
        FrameLayout.LayoutParams floatParams = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        floatParams.topMargin = dp(8);
        root.addView(overlay, floatParams);
        markerBar = new MatchMarkerBar(this);
        overlay.addView(markerBar, new LinearLayout.LayoutParams(-1, dp(42)));
        markerBar.setMarkers(markersMs);
        markerBar.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN
                    || event.getActionMasked() == MotionEvent.ACTION_MOVE) showControls();
            return false; // 继续交给 MatchMarkerBar.onTouchEvent 处理拖动
        });
        markerBar.setOnSeekListener(position -> {
            seekTo(position);
            showControls();
        });
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setGravity(Gravity.CENTER);
        status.setText("正在加载 Twitch 播放器…");
        overlay.addView(status, new LinearLayout.LayoutParams(-1, dp(28)));
        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        overlay.addView(controls);
        Button next = button(controls, "下一场");
        next.setOnClickListener(v -> {
            Long point = markersMs.higher(positionMs + 1000L);
            if (point != null) seekTo(point);
            showControls();
        });
        overlay.setVisibility(View.GONE);

        SharedPreferences preferences = getSharedPreferences("ranked_vod_progress", MODE_PRIVATE);
        long savedMs = preferences.getLong("vod_" + videoId, -1);
        initialPositionMs = savedMs >= 0 ? savedMs : markersMs.isEmpty() ? 0 : markersMs.first();
        long start = initialPositionMs / 1000;
        String html = "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<style>html,body,#player{margin:0;width:100%;height:100%;min-width:400px;min-height:300px;background:#000;overflow:hidden}</style>"
                + "<script src='https://player.twitch.tv/js/embed/v1.js'></script></head><body><div id='player'></div><script>"
                + "window.matchReady=false;window.matchPlayer=new Twitch.Player('player',{width:'100%',height:'100%',"
                + "video:'v" + videoId + "',parent:['localhost'],autoplay:false,time:'" + twitchTime(start) + "'});"
                + "window.lastQualityCheck=0;window.lockHighestQuality=function(){try{"
                + "var player=window.matchPlayer,qualities=player.getQualities();if(!qualities||!qualities.length)return;"
                + "var best=null,bestScore=-1;"
                + "qualities.forEach(function(q){"
                + "var id=typeof q==='string'?q:(q&&(q.group||q.name))||'';"
                + "if(!id||id==='auto'||id==='audio_only')return;"
                + "if(id==='chunked'){best='chunked';bestScore=1e12;return;}"
                + "var m=/(\\d+)p(\\d*)/i.exec(id);"
                + "var score=m?(Number(m[1])*1000+Number(m[2]||0)):(q&&q.height?Number(q.height)*1000:(q&&q.bitrate?Number(q.bitrate):0));"
                + "if(score>bestScore){best=id;bestScore=score;}"
                + "});"
                + "var cur=player.getQuality();var curId=typeof cur==='string'?cur:(cur&&cur.group)||'';"
                + "if(best&&curId!==best)player.setQuality(best);"
                + "}catch(e){console.warn('无法设置 Twitch 最高画质',e);}};"
                + "window.matchPlayer.addEventListener(Twitch.Player.READY,function(){window.matchReady=true;window.lockHighestQuality();});"
                + "window.matchPlayer.addEventListener(Twitch.Player.PLAYING,window.lockHighestQuality);"
                + "</script></body></html>";
        // parent 必须与加载页面的域名一致。此 HTML 仅加载在本应用的 localhost 来源中。
        webView.loadDataWithBaseURL("https://localhost/", html, "text/html", "UTF-8", null);
        handler.post(poll);
        handler.postDelayed(periodicSave, PROGRESS_SAVE_INTERVAL_MS);
    }

    private void installSpeedBridge() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                || !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return;
        try {
            java.util.Set<String> origins = Collections.singleton("https://*.twitch.tv");
            WebViewCompat.addWebMessageListener(webView, "speedBridge", origins,
                    (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                        if (isMainFrame || sourceOrigin == null) return;
                        String data = message.getData();
                        if ("ready".equals(data)) {
                            runOnUiThread(() -> {
                                speedProxy = replyProxy;
                                replyProxy.postMessage("lockQuality");
                            });
                        } else if ("rate:2".equals(data) || "rate:restore".equals(data)
                                || (data != null && data.startsWith("quality:"))) {
                            android.util.Log.d("RankedVodActivity", "Twitch frame " + data);
                        }
                    });
            String script = "(function(){"
                    + "var HIGH_QUALITY=JSON.stringify({default:'chunked'});"
                    + "function enforceQualityStorage(){"
                    + "try{window.localStorage.setItem('video-quality',HIGH_QUALITY);}catch(e){}"
                    + "}"
                    + "try{"
                    + "var origSetItem=Storage.prototype.setItem;"
                    + "if(!window.__rankedQualityPatched){"
                    + "window.__rankedQualityPatched=true;"
                    + "Storage.prototype.setItem=function(k,v){"
                    + "if(k==='video-quality'){try{var parsed=JSON.parse(v);if(!parsed||!parsed.default||parsed.default==='auto'){v=HIGH_QUALITY;}}catch(e){v=HIGH_QUALITY;}}"
                    + "return origSetItem.call(this,k,v);"
                    + "};"
                    + "}"
                    + "origSetItem.call(window.localStorage,'video-quality',HIGH_QUALITY);"
                    + "}catch(e){}"
                    + "var previous=1;function locate(){var video=document.querySelector('video');"
                    + "if(!video)return false;if(window.__rankedSpeedBound)return true;window.__rankedSpeedBound=true;"
                    + "enforceQualityStorage();"
                    + "video.addEventListener('playing',enforceQualityStorage);"
                    + "speedBridge.onmessage=function(event){"
                    + "if(event.data==='lockQuality'){enforceQualityStorage();speedBridge.postMessage('quality:chunked');return;}"
                    + "var v=document.querySelector('video');if(!v)return;"
                    + "if(event.data==='2'){previous=v.playbackRate;v.playbackRate=2;speedBridge.postMessage('rate:'+v.playbackRate);}"
                    + "else if(event.data==='restore'){v.playbackRate=previous;speedBridge.postMessage('rate:restore');}};"
                    + "speedBridge.postMessage('ready');return true;}"
                    + "if(!locate()){var observer=new MutationObserver(function(){if(locate())observer.disconnect();});"
                    + "observer.observe(document,{childList:true,subtree:true});}})();";
            WebViewCompat.addDocumentStartJavaScript(webView, script, origins);
        } catch (RuntimeException e) {
            android.util.Log.w("RankedVodActivity", "无法安装 Twitch 子 frame 倍速与画质脚本", e);
        }
    }

    private static String parseTwitchVideoId(String url) {
        if (url == null) return null;
        Uri uri = Uri.parse(url);
        String host = uri.getHost();
        if (host == null || !(host.equalsIgnoreCase("twitch.tv") || host.toLowerCase(Locale.ROOT).endsWith(".twitch.tv"))) return null;
        List<String> segments = uri.getPathSegments();
        for (int i = 0; i + 1 < segments.size(); i++) {
            if (segments.get(i).equals("videos") || segments.get(i).equals("v")) {
                String id = segments.get(i + 1);
                return id.matches("[0-9]+") ? id : null;
            }
        }
        return null;
    }

    private static String twitchTime(long seconds) {
        return seconds / 3600 + "h" + seconds % 3600 / 60 + "m" + seconds % 60 + "s";
    }

    private static String format(long milliseconds) {
        long seconds = milliseconds / 1000;
        return String.format(Locale.getDefault(), "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    private void seekTo(long targetMs) {
        if (!playerReady || webView == null) return;
        long clamped = Math.max(0, Math.min(targetMs, durationMs));
        positionMs = clamped;
        pendingSeekMs = clamped;
        pendingSeekAt = android.os.SystemClock.elapsedRealtime();
        suspiciousZeroPolls = 0;
        lastSuspiciousMs = -1;
        markerBar.update(positionMs, durationMs);
        webView.evaluateJavascript("window.matchPlayer.seek(" + clamped / 1000.0 + ");", null);
        savePositionAsync();
    }

    private void savePositionAsync() {
        if (!initialPositionApplied || videoId == null) return;
        final String key = "vod_" + videoId;
        final String timeKey = "vod_" + videoId + "_saved_at";
        final long pos = positionMs;
        if (pos == lastSavedPositionMs) return;
        lastSavedPositionMs = pos;
        if (!saveExecutor.isShutdown()) {
            saveExecutor.execute(() -> getSharedPreferences("ranked_vod_progress", MODE_PRIVATE)
                    .edit()
                    .putLong(key, pos)
                    .putLong(timeKey, System.currentTimeMillis())
                    .commit());
        }
    }

    private void savePositionSync() {
        if (!initialPositionApplied || videoId == null) return;
        long pos = positionMs;
        lastSavedPositionMs = pos;
        getSharedPreferences("ranked_vod_progress", MODE_PRIVATE)
                .edit()
                .putLong("vod_" + videoId, pos)
                .putLong("vod_" + videoId + "_saved_at", System.currentTimeMillis())
                .commit();
    }

    private void showControls() {
        if (overlay == null) return;
        overlay.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideControls);
        if (!speedHeld) handler.postDelayed(hideControls, 5_000);
    }

    private Button button(LinearLayout parent, String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextColor(Color.WHITE);
        button.setAllCaps(false);
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.argb(165, 38, 56, 88));
        background.setCornerRadius(dp(24));
        button.setBackground(background);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(44), 1);
        params.setMargins(dp(6), 0, dp(6), 0);
        parent.addView(button, params);
        return button;
    }

    private int dp(float value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }

    @Override protected void onPause() {
        savePositionSync();
        super.onPause();
    }

    @Override protected void onStop() {
        savePositionSync();
        super.onStop();
    }

    @Override protected void onDestroy() {
        savePositionSync();
        handler.removeCallbacks(poll);
        handler.removeCallbacks(periodicSave);
        handler.removeCallbacks(hideControls);
        handler.removeCallbacks(startDoubleSpeed);
        saveExecutor.shutdown();
        if (speedHeld && speedProxy != null) speedProxy.postMessage("restore");
        speedProxy = null;
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
