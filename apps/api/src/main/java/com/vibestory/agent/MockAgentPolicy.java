package com.vibestory.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibestory.provider.TextProperties;
import com.vibestory.provider.TextProvider;
import com.vibestory.provider.TextProviders;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Deterministic model double; tools and persistence still execute through the production runtime. */
@Component
class MockAgentPolicy {
    private final ObjectMapper json;
    private final TextProviders text;
    private final TextProperties config;
    private final AgentIntentRouter router;
    MockAgentPolicy(ObjectMapper json, TextProviders text, TextProperties config, AgentIntentRouter router) {
        this.json = json;
        this.text = text;
        this.config = config;
        this.router = router;
    }

    JsonNode respond(String role, JsonNode messages) throws InterruptedException {
        if(role.equals("COMPACT")) return summarize(messages);
        String instruction="";
        for(var message:messages) if(message.path("role").asText().equals("user")) instruction=message.path("content").asText();
        JsonNode references = json.createArrayNode();
        int separator = instruction.lastIndexOf(AgentReferences.PROMPT_SEPARATOR);
        if (role.equals("MAIN") && separator >= 0) {
            try {
                var selected = json.readTree(instruction.substring(separator + AgentReferences.PROMPT_SEPARATOR.length()));
                if (selected.isArray()) {
                    references = selected;
                    instruction = instruction.substring(0, separator);
                }
            } catch (java.io.IOException ignored) { }
        }
        var byCall=new java.util.LinkedHashMap<String,JsonNode>();
        for(var message:messages) if(message.path("role").asText().equals("assistant") && message.path("content").asText().startsWith("{\"kind\":\"context_summary\"")) {
            try {
                var memo=json.readTree(message.path("content").asText());
                for(var result:memo.path("taskState").path("completed")) byCall.put(result.path("callId").asText(),result);
            } catch(java.io.IOException invalid) { throw new IllegalStateException(invalid); }
        }
        for(var message:messages) if(message.path("role").asText().equals("tool")) {
            try { byCall.put(message.path("tool_call_id").asText(),json.readTree(message.path("content").asText())); }
            catch(java.io.IOException invalid) { throw new IllegalStateException(invalid); }
        }
        var results=new ArrayList<JsonNode>(byCall.values());
        var needed=role.equals("MAIN") ? java.util.Set.of("list_skills","read_skill","get_image_context","read_selected_storyboard_images") : java.util.Set.of("read_input","read_previous");
        for(int i=0;i<results.size();i++) {
            var result=results.get(i);
            if(!needed.contains(result.path("tool").asText()) || !result.path("offloaded").asBoolean()) continue;
            String id=result.path("reference").path("callId").asText();
            var pages=new java.util.TreeMap<Integer,JsonNode>();
            for(var page:results) if(page.path("tool").asText().equals("read_tool_result") && page.path("data").path("reference").asText().equals("tool:"+id))
                pages.put(page.path("data").path("offset").asInt(),page.path("data"));
            var full=new StringBuilder();
            int offset=0;
            while(true) {
                var page=pages.get(offset);
                if(page==null || !page.path("text").isTextual()) return call("read_tool_result",Map.of("callId",id,"offset",offset,"limit",8192));
                full.append(page.path("text").asText());
                if(page.path("nextOffset").isMissingNode() || page.path("nextOffset").isNull()) break;
                offset=page.path("nextOffset").asInt();
            }
            try { results.set(i,json.readTree(full.toString())); }
            catch(java.io.IOException invalid) { throw new IllegalStateException(invalid); }
        }
        String skill = role.equals("MAIN") ? "workflow" : role.toLowerCase();
        if (results.stream().noneMatch(r -> r.path("ok").asBoolean() && r.path("tool").asText().equals("load_skill")))
            return call("load_skill", Map.of("id", skill));
        if (!role.equals("MAIN")) return child(role, instruction, results);
        if (find(results, "get_status") == null) return call("get_status", Map.of());
        var assetBatch = find(results, "generate_asset_references");
        if (assetBatch != null) return done(assetBatch.path("error").path("message").asText());
        boolean characters = instruction.contains("人物") || instruction.contains("角色");
        boolean scenes = instruction.contains("场景");
        if ((characters || scenes) && instruction.matches("(?s).*(?:全部|所有|批量|都|缺图).*")
            && instruction.matches("(?s).*(?:生成|出图).*")
            && !instruction.matches("(?s).*(?:分镜|配方|再生成|重新生成|重做|不要生成|别生成).*")
            && references.valueStream().noneMatch(ref -> ref.path("kind").asText().equals("RECIPE"))) {
            if (find(results, "get_status").path("data").path("message").asText().equals("请先选择项目或分集"))
                return done("请先打开要生成素材参考图的项目");
            return call("generate_asset_references", Map.of("type", characters && scenes ? "ALL" : characters ? "CHARACTER" : "SCENE"));
        }
        var scriptResult = find(results, "episode_script");
        if (scriptResult != null) return done(scriptResult.path("error").path("message").asText());
        if (instruction.matches("(?s).*(?:刚才|刚写|上一条回复).*(?:保存|存到|写入|写进|用作正文).*"))
            return call("episode_script", Map.of("action", "SAVE_REPLY"));
        if (instruction.matches("(?s).*(?:开场|按设定|原创).*(?:保存|存到|写入|写进|填上).*"))
            return call("episode_script", Map.of("action", "WRITE", "brief", instruction));
        if (AgentTools.requestsContinuation(instruction) && (AgentTools.requestsNewEpisode(instruction)
                || instruction.matches("(?s).*(?:上一集|上集|前一集|上回|上一话).*"))) {
            if (find(results, "get_status").path("data").path("message").asText().equals("请先选择项目或分集"))
                return done("请先打开要续写的项目");
            var count = java.util.regex.Pattern.compile("(\\d{1,3})\\s*(?:个)?\\s*(?:分镜|镜头|镜)").matcher(instruction);
            var title = java.util.regex.Pattern.compile("(?:叫|名为)《([^》]+)》").matcher(instruction);
            return call("episode_script", Map.of("action", "CONTINUE", "output", "SCRIPT_AND_SHOTS",
                "target", AgentTools.requestsNewEpisode(instruction) ? "APPEND" : "CURRENT",
                "title", title.find() ? title.group(1) : "",
                "shotCount", count.find() ? Integer.parseInt(count.group(1)) : 0));
        }
        var image = imageRequest(instruction, results, references);
        if (image != null) return image;
        if (instruction.matches("(?s).*(?:镜头|分镜).*(?:太多|精简|压到|减少|合并).*")) {
            var delegated = find(results, "delegate_child");
            if (delegated == null) {
                var status = find(results, "get_status").path("data");
                var target = java.util.regex.Pattern.compile("(?:压到|减到|改为|精简到)\\s*(\\d{1,3})\\s*(?:个)?(?:镜头|分镜|镜)").matcher(instruction);
                boolean explicitTarget = target.find();
                int currentCount = status.path("episodeWorkflow").path("storyboard").path("shots").asInt();
                int count = explicitTarget ? Integer.parseInt(target.group(1)) : status.path("storyboardRequirements").path("requestedShotCount").asInt();
                if (count == 0 || !explicitTarget && count >= currentCount) count = Math.max(1, currentCount / 2);
                return call("delegate_child", Map.of("role", "STORYBOARD", "shotCount", count,
                    "instruction", "保留正文和关键情节，合并已有镜头，精简到" + count + "个分镜。用户反馈：" + instruction));
            }
            if (!delegated.path("ok").asBoolean()) return done(delegated.path("error").path("message").asText());
            var waited = find(results, "await_child");
            if (waited == null) return call("await_child", Map.of("id", delegated.path("data").path("id").asText()));
            return done("已按目标镜数整理精简分镜草案，请审阅后应用。正文保持不变，现有镜头尚未替换。");
        }
        var author = java.util.regex.Pattern.compile("(?is)^(?:新增|创建|修改|保存)\\s*(?:Skill|技能)\\s*《([a-z0-9-]+)》[：:]\\s*([\\s\\S]+)$").matcher(instruction);
        if (author.matches()) {
            String id = author.group(1);
            var listing = find(results,"list_skills");
            if (listing == null) return call("list_skills",Map.of());
            JsonNode existing = null;
            for (var item : listing.path("data")) if (item.path("id").asText().equals(id)) existing=item;
            var current = find(results,"read_skill");
            if (existing != null && current == null) return call("read_skill",Map.of("id",id));
            var saved = find(results,"save_skill");
            if (saved != null) return done(saved.path("ok").asBoolean() ? saved.path("data").path("message").asText()
                : saved.path("error").path("message").asText());
            return call("save_skill",Map.of("id",id,"document",author.group(2),
                "expectedVersion",current == null ? "" : current.path("data").path("version").asText()));
        }
        boolean combined = instruction.matches("(?s).*(?:剧本|脚本).*(?:再|然后|并|接着).*分镜.*");
        var delegated = results.stream().filter(r -> r.path("tool").asText().equals("delegate_child") && r.path("ok").asBoolean()).toList();
        if (combined) {
            if (delegated.isEmpty()) return call("delegate_child", Map.of("role", "SCRIPT", "instruction", instruction));
            var last = delegated.getLast();
            String turn = last.path("data").path("id").asText();
            var waited = results.stream().filter(r -> r.path("tool").asText().equals("await_child")
                && r.path("data").path("id").asText().equals(turn)).findFirst().orElse(null);
            if (waited == null) return call("await_child", Map.of("id", turn));
            if (!waited.path("ok").asBoolean()) return done(waited.path("error").path("message").asText());
            if (delegated.size() == 1) return call("delegate_child", Map.of("role", "STORYBOARD", "instruction", instruction));
            return done("剧本与分镜草案已就绪。分镜草案版本 " + turn + "。");
        }
        WorkbenchSkills.Command command = null;
        try { command = WorkbenchSkills.route(instruction); } catch (IllegalArgumentException ignored) { }
        if (command != null && (command.action() == WorkbenchSkills.Action.PREPARE_SCRIPT
                || command.action() == WorkbenchSkills.Action.PLAN_STORYBOARD)) {
            if (find(results, "delegate_child") != null) return done(results.getLast().path("data").path("message").asText("已派发创作子 Agent"));
            String childRole = command.action() == WorkbenchSkills.Action.PREPARE_SCRIPT ? "SCRIPT" : "STORYBOARD";
            return call("delegate_child", Map.of("role", childRole, "instruction", command.text(1) == null ? "" : command.text(1)));
        }
        var action = find(results, "execute_action");
        if (action != null) return done(action.path("ok").asBoolean() ? action.path("data").path("message").asText()
            : action.path("error").path("message").asText());
        if (results.stream().noneMatch(r -> r.path("tool").asText().equals("load_skill") && r.path("data").path("id").asText().equals("workbench")))
            return call("load_skill", Map.of("id", "workbench"));
        if (!AgentIntentRouter.known(instruction)) {
            try {
                var status = find(results, "get_status").path("data");
                var plan = status.path("episodeWorkflow").isObject()
                    ? json.treeToValue(status.path("episodeWorkflow"), EpisodeWorkflow.EpisodePlan.class) : null;
                String mapped = router.suggest(instruction, true, plan, null);
                if (mapped == null) return done("暂时无法识别这条指令，可以输入 / 查看可用操作。");
                instruction = mapped;
            } catch (Exception invalid) { throw new IllegalStateException(invalid); }
        }
        return call("execute_action", Map.of("instruction", instruction));
    }

    private JsonNode imageRequest(String instruction, List<JsonNode> results, JsonNode references) {
        if (instruction.matches("(?s).*(?:这几张|这些|选中的|这组)分镜图.*(?:挺好|满意|喜欢|不错).*(?:总结|保存|沉淀).*配方.*")
            && !instruction.matches("(?s).*(?:不满意|不喜欢|不用保存|不要保存).*")) {
            var saved = find(results, "save_image_recipe");
            if (saved != null) return done(saved.path("error").path("message").asText());
            var selected = find(results, "read_selected_storyboard_images");
            if (selected == null) return call("read_selected_storyboard_images", Map.of());
            if (!selected.path("ok").asBoolean()) return done(selected.path("error").path("message").asText());
            var ids = selected.path("data").path("images").valueStream().map(image -> image.path("imageId").asText()).toList();
            if (ids.isEmpty()) return done("本集没有选中的分镜图，可以先选择想保留的候选图。");
            return call("save_image_recipe", Map.of("imageIds", ids, "accept", true, "name", "分镜共用光影",
                "template", "保持项目画面风格和目标镜头的构图。主光采用 {{lighting}}，用明暗层次把主体和背景分开。"));
        }
        var linkedAssets = references.valueStream().filter(reference -> !reference.path("kind").asText().equals("RECIPE")).toList();
        JsonNode referencedAsset = linkedAssets.size() == 1 && instruction.matches("(?s)^(?:请)?(?:生成|给它生成)(?:一版|一张)?参考图.*")
            ? linkedAssets.getFirst() : null;
        boolean linkedRecipe = references.valueStream().anyMatch(reference -> reference.path("kind").asText().equals("RECIPE"));
        if (linkedRecipe && instruction.matches("^(?:请)?给第\\s*[1-9][0-9]*\\s*镜生成分镜图[。！!]?$"))
            instruction = instruction.replaceFirst("^(?:请)?给第\\s*([1-9][0-9]*)\\s*镜生成分镜图.*$", "生成第$1镜分镜图：使用所选配方");
        var shot = java.util.regex.Pattern.compile("^(纠正|重画|生成)第\\s*([1-9][0-9]*)\\s*镜(?:分镜图)?[：:,，]\\s*(.+)$", java.util.regex.Pattern.DOTALL).matcher(instruction);
        var asset = java.util.regex.Pattern.compile("^(纠正|重画|生成)(角色|场景)《([^》]+)》[：:,，]\\s*(.+)$", java.util.regex.Pattern.DOTALL).matcher(instruction);
        var evaluation = java.util.regex.Pattern.compile("^(满意|不满意)第\\s*([1-9][0-9]*)\\s*镜(?:[，,].*)?$", java.util.regex.Pattern.DOTALL).matcher(instruction);
        var assetEvaluation = java.util.regex.Pattern.compile("^(满意|不满意)(角色|场景)《([^》]+)》(?:[，,].*)?$", java.util.regex.Pattern.DOTALL).matcher(instruction);
        var saveRecipe = java.util.regex.Pattern.compile(
            "^(?:保存|沉淀)(?:第\\s*([1-9][0-9]*)\\s*镜|(角色|场景)《([^》]+)》)为(?:创作)?配方《([^》]+)》(?:[：:]\\s*(.+))?$",
            java.util.regex.Pattern.DOTALL).matcher(instruction);
        var acceptAndSave = java.util.regex.Pattern.compile(
            "^(?:这个)?第\\s*([1-9][0-9]*|[一二三四五六七八九十])\\s*(?:个分镜|镜(?:头)?)[^。]*满意[^。]*(?:保存|沉淀)[^。]*配方.*$")
            .matcher(instruction);
        boolean isShot = shot.matches();
        boolean isAsset = asset.matches();
        boolean isAssetEvaluation = assetEvaluation.matches();
        boolean isEvaluation = evaluation.matches() || isAssetEvaluation;
        boolean isRecipe = saveRecipe.matches();
        boolean isAcceptedRecipe = acceptAndSave.matches() && !instruction.contains("不满意");
        if (!isShot && !isAsset && !isEvaluation && !isRecipe && !isAcceptedRecipe && referencedAsset == null) return null;
        if (results.stream().noneMatch(r -> r.path("tool").asText().equals("load_skill") && r.path("data").path("id").asText().equals("image-learning")))
            return call("load_skill", Map.of("id", "image-learning"));
        String assetKind = isRecipe ? saveRecipe.group(2) : isAsset ? asset.group(2) : isAssetEvaluation ? assetEvaluation.group(2) : null;
        String type = referencedAsset != null ? referencedAsset.path("kind").asText()
            : assetKind == null ? "SHOT" : assetKind.equals("角色") ? "CHARACTER" : "SCENE";
        String target = referencedAsset != null ? "id:" + referencedAsset.path("id").asText() : isRecipe ? saveRecipe.group(assetKind == null ? 1 : 3)
            : isAcceptedRecipe ? decimalShotNumber(acceptAndSave.group(1))
            : isAsset ? asset.group(3) : isShot ? shot.group(2) : isAssetEvaluation ? assetEvaluation.group(3) : evaluation.group(2);
        var context = find(results, "get_image_context");
        if (context == null) return call("get_image_context", Map.of("targetType", type, "target", target));
        if (!context.path("ok").asBoolean()) return done(context.path("error").path("message").asText());
        var data = context.path("data");
        if (isAcceptedRecipe) {
            var saved = find(results, "save_image_recipe");
            if (saved != null) return done(saved.path("ok").asBoolean() ? "" : saved.path("error").path("message").asText());
            var chosen = selectedOrOnlyExample(data.path("examples"));
            if (chosen == null) return done("请先在工作台选择要保存为配方的候选图。");
            return call("save_image_recipe", Map.of("taskId", chosen.path("taskId").asText(), "accept", true,
                "name", "第" + target + "镜光影", "template", "沿用目标镜头的景别和构图。以 {{lighting}} 表现空间的明暗层次，主体轮廓保持清晰。"));
        }
        if (isRecipe) {
            var saved = find(results, "save_image_recipe");
            if (saved != null) return done(saved.path("ok").asBoolean()
                ? "已保存配方「" + saved.path("data").path("name").asText() + "」，可在对话栏的「创作配方」查看。"
                : saved.path("error").path("message").asText());
            var latest = data.path("creations").path(0);
            if (!latest.path("decision").asText().equals("ACCEPTED")) return done("请先告诉我是否满意这次出图，再保存配方。");
            String template = saveRecipe.group(5) == null ? latest.path("instruction").asText() : saveRecipe.group(5).strip();
            if (template.isBlank()) return done("请补充想复用的画面要求。");
            return call("save_image_recipe", Map.of("id", latest.path("id").asText(), "name", saveRecipe.group(4), "template", template));
        }
        if (isEvaluation) {
            boolean satisfied = (isAssetEvaluation ? assetEvaluation.group(1) : evaluation.group(1)).equals("满意");
            var latest = data.path("creations").path(0);
            var evaluated = find(results, "evaluate_image");
            if (evaluated == null) {
                String decision = satisfied ? "ACCEPTED" : "REJECTED";
                if (!latest.isMissingNode()) return call("evaluate_image", Map.of("id", latest.path("id").asText(), "decision", decision));
                var chosen = selectedOrOnlyExample(data.path("examples"));
                if (chosen == null) return done("请先在工作台选择要评价的候选图。");
                return call("evaluate_image", Map.of("taskId", chosen.path("taskId").asText(), "decision", decision));
            }
            if (!evaluated.path("ok").asBoolean()) return done(evaluated.path("error").path("message").asText());
            if (instruction.contains("记住") && satisfied) {
                if (latest.path("instruction").asText().isBlank()) return done("已记录满意。请告诉我具体想记住哪条画面偏好。");
                var saved = find(results, "remember_image_preference");
                if (saved != null) return done(saved.path("ok").asBoolean() ? "已记录满意结果并保存可编辑的创作偏好。" : saved.path("error").path("message").asText());
                String range = instruction.matches("(?s).*(?:个人|所有项目|跨项目|记住我|我的偏好).*") ? "USER" : instruction.contains("项目") ? "PROJECT" : "TARGET";
                return call("remember_image_preference", Map.of("id", latest.path("id").asText(), "scope", range, "rule", latest.path("instruction").asText()));
            }
            return done("已记录你对这次图片结果的评价。");
        }
        var made = find(results, "generate_image");
        if (made != null) return done(made.path("ok").asBoolean() ? "已提交图片候选，请生成完成后比较和评价。" : made.path("error").path("message").asText());
        boolean correction = referencedAsset == null && !(isAsset ? asset.group(1) : shot.group(1)).equals("生成");
        var example = data.path("examples").path(0);
        for (var candidate : data.path("examples")) {
            if (candidate.path("selected").asBoolean()) { example = candidate; break; }
        }
        if (correction && example.isMissingNode()) return done("请先生成一张图片，再指定要纠正的结果。");
        var recipe = references.valueStream().filter(reference -> reference.path("kind").asText().equals("RECIPE")
            && reference.path("targetType").asText().equals(type)).findFirst();
        var parameters = new java.util.LinkedHashMap<String, String>();
        if (recipe.isPresent()) {
            var slots = java.util.regex.Pattern.compile("\\{\\{([a-z][a-z0-9_]{0,31})}}")
                .matcher(recipe.get().path("description").asText());
            while (slots.find()) {
                String slot = slots.group(1);
                var value = java.util.regex.Pattern.compile("\\b" + slot + "\\s*=\\s*([^，,；;\\n]+)").matcher(instruction);
                if (!value.find()) return done("请填写配方参数 " + slot + "。");
                parameters.put(slot, value.group(1).strip());
            }
        }
        return call("generate_image", Map.of("targetType", type, "targetId", data.path("targetId").asText(),
            "sourceTaskId", correction ? example.path("taskId").asText() : "",
            "instruction", referencedAsset != null ? instruction : isAsset ? asset.group(4) : shot.group(3),
            "recipeVersionId", recipe.map(item -> item.path("id").asText()).orElse(""), "parameters", parameters));
    }

    private static JsonNode selectedOrOnlyExample(JsonNode examples) {
        return examples.valueStream().filter(candidate -> candidate.path("selected").asBoolean()).findFirst()
            .orElse(examples.size() == 1 ? examples.get(0) : null);
    }

    private static String decimalShotNumber(String number) {
        int digit = "一二三四五六七八九十".indexOf(number);
        return digit < 0 ? number : Integer.toString(digit + 1);
    }

    private JsonNode child(String role, String instruction, List<JsonNode> results) throws InterruptedException {
        var input = find(results, "read_input");
        if (input == null) return call("read_input", Map.of());
        var previous = find(results, "read_previous");
        if (previous == null) return call("read_previous", Map.of());
        var source = input.path("data");
        if (role.equals("SCRIPT")) {
            if (source.has("brief")) {
                String script = "【第一场】内景 · 夜\n主角看见一件不该出现在这里的物品，停下来核对上面的日期。\n"
                    + "【第二场】门口 · 夜\n门外有人喊出主角的名字。主角握住把手，等声音再次响起。";
                return call("submit_draft", Map.of("draft", Map.of("script", script, "summary", "已完成两场开场剧本")));
            }
            if (source.has("previousEpisode")) {
                String ending = source.path("previousEpisode").asText().strip();
                int tail = Math.max(0, ending.codePointCount(0, ending.length()) - 24);
                String script = "上回的结尾浮现在主角脑海：" + ending.substring(ending.offsetByCodePoints(0, tail)) + "\n"
                    + "次日清晨，主角沿着昨夜的路线回到现场。\n"
                    + "一张陌生的纸条从门缝里滑落。\n"
                    + "主角对照昨晚的线索，认出了纸条上的记号。\n"
                    + "远处传来脚步声，主角攥紧纸条，循声走去。";
                return call("submit_draft", Map.of("draft", Map.of("script", script, "summary", "已承接上一集结尾续写")));
            }
            String prior = previous.path("data").path("script").asText();
            String script = prior.isBlank() ? source.path("source").asText() : prior;
            return call("submit_draft", Map.of("draft", Map.of("script", script,
                "summary", instruction.isBlank() ? "已整理本集脚本" : "Mock 修订记录 · " + CreativeSkill.clip(instruction, 100))));
        }
        var scenes = new ArrayList<TextProvider.SceneOption>();
        source.path("scenes").forEach(s -> scenes.add(new TextProvider.SceneOption(s.asText(), null)));
        var generated = text.generate(new TextProvider.Input("BREAKDOWN", source.path("episodeId").asLong(), "mock",
            config.baseUrl(), config.model(), "agent-loop-mock-v1", 0, 0, source.path("script").asText(), scenes, config.maxTokens(), true));
        var shots = generated.shots();
        int count = source.path("requestedShotCount").asInt();
        if (count > 0 && !shots.isEmpty() && count != shots.size()) {
            var sized = new ArrayList<TextProvider.ShotDraft>(count);
            for (int i = 0; i < count; i++) sized.add(shots.get(i * shots.size() / count));
            shots = List.copyOf(sized);
        }
        return call("submit_draft", Map.of("draft", Map.of("shots", shots)));
    }

    private JsonNode summarize(JsonNode messages) {
        try {
            var input=json.readTree(messages.get(1).path("content").asText());
            var decisions=new java.util.LinkedHashSet<String>();
            input.path("previousSummary").path("decisions").forEach(v -> decisions.add(v.asText()));
            String original=input.path("previousTail").asText()+input.path("originalHistory").asText();
            int start=0;
            while((start=original.indexOf("关键决定：",start))>=0) {
                start+="关键决定：".length();
                int end=start;
                while(end<original.length() && end<start+180 && original.charAt(end)!='"'
                    && original.charAt(end)!='\\' && original.charAt(end)!='\n' && original.charAt(end)!='\r') end++;
                if(end>start) decisions.add(original.substring(start,end));
                start=Math.max(end,start+1);
            }
            return done(json.writeValueAsString(Map.of("summary","已按原始存档整理至第 "+(input.path("part").asInt()+1)+" 块",
                "decisions",decisions.stream().limit(12).toList(),"pending",List.of())));
        } catch(java.io.IOException invalid) { throw new IllegalStateException(invalid); }
    }

    private JsonNode find(List<JsonNode> results, String tool) {
        return results.stream().filter(r -> r.path("tool").asText().equals(tool)).reduce((a,b) -> b).orElse(null);
    }
    private JsonNode call(String name, Map<String, ?> args) {
        try {
            return json.valueToTree(Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of(
                "id", "call_" + UUID.randomUUID(), "type", "function", "function", Map.of("name", name, "arguments", json.writeValueAsString(args))))));
        } catch (Exception invalid) { throw new IllegalStateException(invalid); }
    }
    private JsonNode done(String content) { return json.valueToTree(Map.of("role", "assistant", "content", content)); }
}
