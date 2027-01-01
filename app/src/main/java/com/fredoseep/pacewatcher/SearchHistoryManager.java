package com.fredoseep.pacewatcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

public class SearchHistoryManager {
    private static final String PREFS_NAME = "ranked_search_history";
    private static final String KEY_HISTORY = "history_list";
    private static final int MAX_HISTORY_SIZE = 20;

    public static List<String> getHistory(Context context) {
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_HISTORY, "[]");
        List<String> list = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                String name = array.optString(i, "").trim();
                if (!name.isEmpty()) {
                    list.add(name);
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static List<String> addPlayer(Context context, String playerName) {
        List<String> list = getHistory(context);
        if (TextUtils.isEmpty(playerName)) return list;
        String trimmed = playerName.trim();
        if (trimmed.isEmpty()) return list;

        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).equalsIgnoreCase(trimmed)) {
                list.remove(i);
            }
        }
        list.add(0, trimmed);
        while (list.size() > MAX_HISTORY_SIZE) {
            list.remove(list.size() - 1);
        }
        save(context, list);
        return list;
    }

    public static List<String> removePlayer(Context context, String playerName) {
        List<String> list = getHistory(context);
        if (TextUtils.isEmpty(playerName)) return list;
        String trimmed = playerName.trim();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).equalsIgnoreCase(trimmed)) {
                list.remove(i);
            }
        }
        save(context, list);
        return list;
    }

    public static void clear(Context context) {
        save(context, new ArrayList<>());
    }

    private static void save(Context context, List<String> list) {
        JSONArray array = new JSONArray();
        for (String item : list) {
            array.put(item);
        }
        context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_HISTORY, array.toString())
                .apply();
    }
}
