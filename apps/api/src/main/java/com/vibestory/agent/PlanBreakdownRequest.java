package com.vibestory.agent;

import com.vibestory.common.ApiException;
import java.util.regex.Pattern;

/** Freezes an optional follow-on task; this parses counts, not permission to act. */
record PlanBreakdownRequest(boolean enabled, Integer shotsPerEpisode) {
    private static final Pattern COUNT = Pattern.compile("(?:每|各)(?:一)?(?:集|话)\\s*(?:都|各)?\\s*(?:拆成|拆为|规划|安排|大概|约|要|用|改为)?\\s*([0-9]{1,4}|[一二两三四五六七八九十百零]{1,6})\\s*(?:个)?\\s*(?:分镜|镜头|画面)");
    private static final Pattern SKIP = Pattern.compile("(?:不要|不用|先不|别|无需)[^，。；\\n]{0,12}(?:分镜|拆镜|拆解镜头)");

    static PlanBreakdownRequest resolve(String source, String notes, Boolean enabled, Integer count) {
        return resolve(source, notes, enabled, count, null);
    }

    static PlanBreakdownRequest resolve(String source, String notes, Boolean enabled, Integer count,
                                        PlanBreakdownRequest previous) {
        if (count != null && (count < 1 || count > 300)) throw ApiException.badRequest("每集分镜数量须为 1 至 300");
        if (Boolean.FALSE.equals(enabled) || enabled == null && SKIP.matcher(notes.isBlank() && previous == null ? source : notes).find())
            return new PlanBreakdownRequest(false, null);
        if (count == null) count = count(notes);
        if (enabled == null && count == null && previous != null) return previous;
        if (count == null) count = previous != null && previous.enabled() ? previous.shotsPerEpisode() : count(source);
        return new PlanBreakdownRequest(Boolean.TRUE.equals(enabled) || count != null, count);
    }

    private static Integer count(String text) {
        var matcher = COUNT.matcher(text);
        Integer result = null;
        while (matcher.find()) {
            String value = matcher.group(1);
            if (value.matches("[0-9]+")) result = Integer.parseInt(value);
            else {
                int sum = 0, digit = 0;
                for (char ch : value.toCharArray()) {
                    if (ch == '十' || ch == '百') { sum += Math.max(1, digit) * (ch == '十' ? 10 : 100); digit = 0; }
                    else digit = ch == '两' ? 2 : "零一二三四五六七八九".indexOf(ch);
                }
                result = sum + digit;
            }
        }
        if (result != null && (result < 1 || result > 300)) throw ApiException.badRequest("每集分镜数量须为 1 至 300");
        return result;
    }
}
