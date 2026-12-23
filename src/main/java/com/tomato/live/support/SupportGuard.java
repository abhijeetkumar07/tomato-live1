package com.tomato.live.support;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Rejects a model answer that asserts any order status other than the real one. */
public final class SupportGuard {
    private SupportGuard() {}


    private static final Map<String, List<String>> STATUS_PHRASES = new LinkedHashMap<>();
    static {
        STATUS_PHRASES.put("CANCELLED", List.of("cancelled", "canceled"));
        STATUS_PHRASES.put("DELIVERED", List.of("delivered", "has arrived", "was dropped off", "has been dropped"));
        STATUS_PHRASES.put("PICKED_UP", List.of("picked up", "picked_up", "on the way", "on its way", "out for delivery", "in transit"));
        STATUS_PHRASES.put("READY", List.of("is ready", "ready for pickup", "assigning", "finding a rider", "looking for a rider"));
        STATUS_PHRASES.put("ACCEPTED", List.of("being prepared", "preparing", "accepted", "in the kitchen"));
        STATUS_PHRASES.put("PLACED", List.of("awaiting confirmation", "not yet accepted", "waiting for the restaurant"));
    }

    /** True if every status the answer asserts matches the real one. Conservative: any doubt -> template. */
    public static boolean consistent(String answer, String actual) {
        String s = answer.toLowerCase(Locale.ROOT);
        for (var e : STATUS_PHRASES.entrySet()) {
            if (e.getKey().equals(actual)) continue;
            for (String phrase : e.getValue()) {
                int i = s.indexOf(phrase);
                if (i < 0) continue;
                // allow "will be delivered", "not yet picked up", "before it is picked up" style future/negated mentions
                String before = s.substring(Math.max(0, i - 16), i);
                if (before.contains("not") || before.contains("will") || before.contains("once") || before.contains("before")
                        || before.contains("until") || before.contains("after")) continue;
                if (e.getKey().equals("ACCEPTED") && List.of("READY", "PICKED_UP", "DELIVERED").contains(actual)
                        && phrase.equals("accepted")) continue; // "the rider accepted" is fine later on
                if (e.getKey().equals("READY") && phrase.equals("is ready") && "PICKED_UP".equals(actual)) continue;
                return false;
            }
        }
        return true;
    }

}
