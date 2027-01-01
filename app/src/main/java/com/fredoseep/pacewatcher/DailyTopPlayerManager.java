package com.fredoseep.pacewatcher;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

public class DailyTopPlayerManager {
    private static final String TAG = "DailyTopPlayerManager";
    private static final String LEADERBOARD_URL = "https://api.mcsrranked.com/leaderboard";
    private static final String PREFS_NAME = "daily_top_player";
    private static final String KEY_NICKNAME = "top_player_nickname";
    private static final String KEY_RANK = "top_player_rank";
    private static final String KEY_ELO = "top_player_elo";
    private static final String KEY_DATE = "top_player_date";
    private static final String EXCLUDED_FIRST_PLAYER = "edcr";
    private static final int ALARM_REQUEST_CODE = 10001;

    public static class TopPlayerRecord {
        public final String nickname;
        public final int rank;
        public final int eloRate;
        public final String date;

        public TopPlayerRecord(String nickname, int rank, int eloRate, String date) {
            this.nickname = nickname;
            this.rank = rank;
            this.eloRate = eloRate;
            this.date = date;
        }
    }

    public interface Callback {
        void onResult(TopPlayerRecord record);
    }

    public static TopPlayerRecord getSavedRecord(Context context) {
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String nickname = prefs.getString(KEY_NICKNAME, null);
        if (TextUtils.isEmpty(nickname)) {
            return null;
        }
        int rank = prefs.getInt(KEY_RANK, 1);
        int elo = prefs.getInt(KEY_ELO, -1);
        String date = prefs.getString(KEY_DATE, "");
        return new TopPlayerRecord(nickname, rank, elo, date);
    }

    public static boolean isUpdatedToday(Context context) {
        TopPlayerRecord record = getSavedRecord(context);
        return record != null && todayDateString().equals(record.date);
    }

    public static void ensureTodayRecordAsync(Context context, Callback callback) {
        Context appContext = context.getApplicationContext();
        scheduleNextMidnight(appContext);
        if (isUpdatedToday(appContext)) {
            if (callback != null) {
                TopPlayerRecord existing = getSavedRecord(appContext);
                new Handler(Looper.getMainLooper()).post(() -> callback.onResult(existing));
            }
            return;
        }
        fetchAndSaveAsync(appContext, callback);
    }

    public static void fetchAndSaveAsync(Context context, Callback callback) {
        Context appContext = context.getApplicationContext();
        new Thread(() -> {
            TopPlayerRecord record = fetchAndSaveBlocking(appContext);
            if (callback != null) {
                TopPlayerRecord result = record != null ? record : getSavedRecord(appContext);
                new Handler(Looper.getMainLooper()).post(() -> callback.onResult(result));
            }
        }).start();
    }

    public static TopPlayerRecord fetchAndSaveBlocking(Context context) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(LEADERBOARD_URL);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setRequestMethod("GET");
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                Log.e(TAG, "fetchAndSaveBlocking: HTTP " + code);
                return null;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }

            JSONObject root = new JSONObject(sb.toString());
            if (!"success".equals(root.optString("status"))) {
                Log.e(TAG, "fetchAndSaveBlocking: API status not success");
                return null;
            }
            JSONObject data = root.optJSONObject("data");
            if (data == null) return null;
            JSONArray users = data.optJSONArray("users");
            if (users == null || users.length() == 0) return null;

            JSONObject selected = selectTopPlayer(users);
            if (selected == null) return null;

            String nickname = selected.optString("nickname", "").trim();
            if (nickname.isEmpty()) return null;
            int rank = selected.optInt("eloRank", 1);
            int elo = selected.optInt("eloRate", -1);
            String today = todayDateString();

            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit()
                    .putString(KEY_NICKNAME, nickname)
                    .putInt(KEY_RANK, rank)
                    .putInt(KEY_ELO, elo)
                    .putString(KEY_DATE, today)
                    .apply();

            Log.d(TAG, "Daily top player saved: " + nickname + " (rank=" + rank + ", elo=" + elo + ", date=" + today + ")");
            return new TopPlayerRecord(nickname, rank, elo, today);
        } catch (Exception e) {
            Log.e(TAG, "fetchAndSaveBlocking failed", e);
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    static JSONObject selectTopPlayer(JSONArray users) {
        if (users == null || users.length() == 0) return null;
        JSONObject first = users.optJSONObject(0);
        if (first == null) return null;
        String firstName = first.optString("nickname", "").trim();
        if (EXCLUDED_FIRST_PLAYER.equalsIgnoreCase(firstName)) {
            return users.length() > 1 ? users.optJSONObject(1) : null;
        }
        return first;
    }

    public static void scheduleNextMidnight(Context context) {
        Context appContext = context.getApplicationContext();
        AlarmManager alarmManager = (AlarmManager) appContext.getSystemService(Context.ALARM_SERVICE);
        if (alarmManager == null) return;

        Intent intent = new Intent(appContext, DailyTopPlayerReceiver.class);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                appContext,
                ALARM_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Calendar nextMidnight = Calendar.getInstance();
        nextMidnight.add(Calendar.DAY_OF_YEAR, 1);
        nextMidnight.set(Calendar.HOUR_OF_DAY, 0);
        nextMidnight.set(Calendar.MINUTE, 0);
        nextMidnight.set(Calendar.SECOND, 5);
        nextMidnight.set(Calendar.MILLISECOND, 0);

        alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                nextMidnight.getTimeInMillis(),
                pendingIntent
        );
        Log.d(TAG, "Scheduled daily top player check for " + nextMidnight.getTime());
    }

    private static String todayDateString() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
    }
}
