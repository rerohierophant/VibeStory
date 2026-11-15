package com.vibestory.agent;

import com.vibestory.common.ApiException;
import java.util.regex.Pattern;

final class ScreenplayReply {
    private static final Pattern MARKED = Pattern.compile("<!--\\s*screenplay\\s*-->(.*?)<!--\\s*/screenplay\\s*-->", Pattern.DOTALL);
    private static final String NUMBER = "[0-9零〇一二两三四五六七八九十百]+";
    private static final Pattern SCENE = Pattern.compile(
        "^\\s*(?:#{1,6}\\s*)?(?:[*_【（(]\\s*){0,4}第\\s*" + NUMBER + "\\s*(?:场|幕).*");
    private static final Pattern EPISODE = Pattern.compile(
        "^\\s*(?:#{1,6}\\s*)?(?:[*_【（(]\\s*){0,4}第\\s*" + NUMBER + "\\s*集.*");
    private static final Pattern CHAT = Pattern.compile(
        "^\\s*(?:#{1,6}\\s*)?(?:[*_]{1,2})?(?:以下(?:是|为|只)|以上(?:是|为|只)|下面(?:是|为)|"
            + "需要我(?:把|帮|继续|再|保存|拆)|"
            + "你可以告诉我|(?:如果|如)你(?:想|需要|希望|满意)|(?:这|该)版(?:剧本)?(?:还没|尚未|未)保存|"
            + "我(?:还没有|尚未|没有|未)保存|是否(?:需要|保存)|要不要(?:我|保存)).*");
    private static final Pattern END = Pattern.compile(
        "^\\s*(?:[*_]{1,2})?[（(【](?:全剧终|完|(?:第" + NUMBER + "集[·：:・ ]*)?(?:本集|两场|本章|本幕)?(?:完|结束))[）)】](?:[*_]{1,2})?\\s*$");
    private static final Pattern SEPARATOR = Pattern.compile("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$");
    private static final Pattern NONEMPTY_LINE = Pattern.compile("(?m)^[^\\r\\n]+");

    private ScreenplayReply() {}

    static String extract(String reply, String selection) {
        if (!selection.isEmpty() && !reply.contains(selection))
            throw ApiException.badRequest("请从原回复逐字选取完整的剧本正文");

        var marked = MARKED.matcher(reply);
        String script = null;
        while (marked.find()) {
            String block = marked.group(1).strip();
            if (block.isEmpty() || !selection.isEmpty() && !block.contains(selection)) continue;
            if (script != null) throw ApiException.badRequest("回复里有多版剧本，请明确保存哪一版");
            script = block;
        }
        if (script != null) return selection.isEmpty() ? script : selection;
        if (reply.contains("<!-- screenplay -->") || reply.contains("<!-- /screenplay -->"))
            throw ApiException.badRequest("请从原回复选取边界完整的剧本正文");

        // Older replies did not mark the screenplay. Preserve a contiguous slice of the original text.
        String source = selection.isEmpty() ? reply : selection;
        int start = 0;
        int end = source.length();
        int episode = -1;
        boolean foundScene = false;
        var lines = NONEMPTY_LINE.matcher(source);
        while (lines.find()) {
            String line = lines.group();
            if (!foundScene) {
                if (EPISODE.matcher(line).matches()) episode = lines.start();
                if (!SCENE.matcher(line).matches()) continue;
                start = episode == -1 ? lines.start() : episode;
                foundScene = true;
            } else if (CHAT.matcher(line).matches()) {
                end = lines.start();
                break;
            } else if (END.matcher(line).matches() && (source.substring(lines.end()).isBlank()
                || CHAT.matcher(source.substring(lines.end()).stripLeading().lines().findFirst().orElse("")).matches())) {
                end = lines.end();
                break;
            }
        }
        if (!foundScene && selection.isEmpty())
            throw ApiException.badRequest("请从上一条回复逐字选取剧本正文，省略聊天介绍和收尾");
        if (!foundScene) {
            lines.reset();
            while (lines.find()) {
                if (CHAT.matcher(lines.group()).matches())
                    throw ApiException.badRequest("请选择剧本正文，省略聊天介绍和收尾");
            }
        }
        String body = source.substring(start, end).strip();
        int lastLine = body.lastIndexOf('\n');
        if (lastLine >= 0 && SEPARATOR.matcher(body.substring(lastLine + 1)).matches())
            return body.substring(0, lastLine).stripTrailing();
        return body;
    }
}
