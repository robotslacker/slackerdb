package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.Result;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 某页当前显示的问题：字段错误与页面消息。 */
public final class PageStatus {

    private final Map<String, String> fieldErrors = new LinkedHashMap<>();
    private final List<Result> messages = new ArrayList<>();

    public synchronized void clear() {
        fieldErrors.clear();
        messages.clear();
    }

    public synchronized void fieldError(String key, String message) {
        fieldErrors.putIfAbsent(key, message);
    }

    public synchronized void message(Result r) {
        if (r.message() != null) {
            messages.add(r);
        }
    }

    public synchronized Map<String, String> fieldErrors() {
        return new LinkedHashMap<>(fieldErrors);
    }

    public synchronized List<Result> messages() {
        return List.copyOf(messages);
    }

    public synchronized boolean isEmpty() {
        return fieldErrors.isEmpty() && messages.isEmpty();
    }
}
