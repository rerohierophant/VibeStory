package com.vibestory.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibestory.agent.AgentConversationController.ChatInput;
import com.vibestory.agent.WorkbenchAgent.AgentResult;
import com.vibestory.common.ApiException;
import com.vibestory.common.ScopeGuard;
import com.vibestory.common.TextInput;
import com.vibestory.episode.EpisodeService;
import com.vibestory.experience.ImageExperience;
import com.vibestory.experience.ImageCreationService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Component;

@Component
class AgentTools {
    record Context(Record run, UUID creativeLease) {
        UUID id() { return run.get("id", UUID.class); }
        long user() { return run.get("user_id", Long.class); }
        Long project() { return run.get("project_id", Long.class); }
        Long episode() { return run.get("episode_id", Long.class); }
        String role() { return run.get("role", String.class); }
        UUID turn() { return run.get("creative_turn_id", UUID.class); }
    }
    record Outcome(Object data, AgentResult reply, boolean waiting, boolean terminal) {
        static Outcome data(Object value) { return new Outcome(value, null, false, false); }
    }
    private final DSLContext db;
    private final ObjectMapper json;
    private final WorkbenchCommands commands;
    private final CreativeWorkflows creative;
    private final EpisodeWorkflow workflow;
    private final SkillDirectory skills;
    private final AgentContextManager contexts;
    private final ImageExperience experience;
    private final ImageCreationService imageCreation;
    private final ScopeGuard scope;
    private final EpisodeService episodes;
    private final WorkbenchAgent workbench;
    private final AgentReferences references;
    AgentTools(DSLContext db, ObjectMapper json, WorkbenchCommands commands, CreativeWorkflows creative, EpisodeWorkflow workflow, SkillDirectory skills, AgentContextManager contexts,
               ImageExperience experience, ImageCreationService imageCreation, ScopeGuard scope, EpisodeService episodes,
               WorkbenchAgent workbench, AgentReferences references) {
        this.db = db; this.json = json; this.commands = commands; this.creative = creative; this.workflow = workflow;
        this.skills = skills;
        this.contexts = contexts;
        this.experience = experience;
        this.imageCreation = imageCreation;
        this.scope = scope;
        this.episodes = episodes;
        this.workbench = workbench;
        this.references = references;
    }

    List<Map<String,Object>> definitions(Context context) {
        return definitions(context.role(),context.project(),context.episode(),context.run().get("instruction",String.class));
    }

    List<Map<String,Object>> definitions(String role,Long project,Long episode,String instruction) {
        var tools = new ArrayList<Map<String,Object>>();
        tools.add(definition("read_tool_result","按引用分页读取本运行的原始工具结果，不重新执行业务动作。offset 按 Unicode 字符，limit 最大 8192",Map.of(
            "callId",string(),"offset",Map.of("type","integer"),"limit",Map.of("type","integer")),List.of("callId","offset","limit")));
        tools.add(definition("read_history","读取本运行完整历史存档，包括同一作用域的前序主运行。through 使用摘要 archive 的值，offset 按 Unicode 字符，limit 最大 8192",Map.of(
            "through",Map.of("type","integer"),"offset",Map.of("type","integer"),"limit",Map.of("type","integer")),List.of("through","offset","limit")));
        tools.add(definition("load_skill", "按 ID 加载当前角色可用的 Skill", Map.of("id", string()), List.of("id")));
        if (role.equals("MAIN")) {
            tools.add(definition("get_image_context", "读取本项目的图片、纠正、已确认偏好和配方，无需先加载 Skill。SHOT 填本集镜号，CHARACTER/SCENE 填完整名称", Map.of(
                "targetType", string(), "target", string()), List.of("targetType", "target")));
            tools.add(definition("generate_image", "生成或纠正图片。先读取图片上下文。纠正时 sourceTaskId 填原图任务。按默认配置出图时省略 recipeVersionId 和 parameters，画面要求写入 instruction。使用指定配方时填已读版本及其槽位", Map.of(
                "targetType", string(), "targetId", string(), "sourceTaskId", string(), "instruction", string(), "recipeVersionId", string(),
                "parameters", Map.of("type", "object")), List.of("targetType", "targetId", "instruction")));
            tools.add(definition("evaluate_image", "仅在用户明确评价对应结果时记录 ACCEPTED 或 REJECTED，不能把生成完成等同满意", Map.of(
                "id", string(), "decision", string()), List.of("id", "decision")));
            tools.add(definition("remember_image_preference", "用户要求记住偏好时，将明确满意结果的纠正保存为 TARGET、PROJECT 或 USER 范围的可编辑偏好", Map.of(
                "id", string(), "scope", string(), "rule", string()), List.of("id", "scope", "rule")));
            tools.add(definition("save_image_recipe", "用户明确要求保存配方时，从已满意结果提炼可复用要求。素材由下次目标绑定，文本槽位可写 {{lighting}}", Map.of(
                "id", string(), "name", string(), "template", string()), List.of("id", "name", "template")));
            tools.add(definition("list_skills", "发现共享 Skill 目录中的内置项与个人项，新编辑只对新运行生效", Map.of(), List.of()));
            tools.add(definition("read_skill", "读取 Skill 当前文件用于审阅或编辑，不改变本轮已冻结的执行版本", Map.of("id",string()), List.of("id")));
            tools.add(definition("save_skill", "用户明确要求新增或编辑 Skill 时保存个人文件，expectedVersion 使用读取版本，新建用空字符串", Map.of(
                "id",string(),"document",string(),"expectedVersion",string()), List.of("id","document","expectedVersion")));
            tools.add(definition("get_status", "读取绑定项目 / 集的进度、待审项与产物引用，不返回原文", Map.of(), List.of()));
            tools.add(definition("execute_action", "按 workbench Skill 执行用户明确要求的业务指令", Map.of("instruction", string()), List.of("instruction")));
            if (project != null && episode == null && !AgentIntentRouter.known(instruction)) {
                tools.add(definition("start_project_idea",
                    "在当前空项目保存用户本轮给出的故事想法原文，提交分集草案。仅当用户给出具体剧情设定作为创作起点时使用。讨论、询问和审阅不调用。",
                    Map.of(), List.of()));
            }
            if (project != null && !AgentIntentRouter.known(instruction)) {
                tools.add(definition("read_episode_story",
                    "只读剧本正文。episodeNumber 填集号，0 表示当前集（项目概览为最后一集），-1 表示当前集的上一集。offset 从 0 开始",
                    Map.of("episodeNumber", integer(), "offset", integer()), List.of("episodeNumber", "offset")));
                tools.add(definition("rename_episode", "用户要求改集名时，在当前项目内按集号修改。episodeNumber 为 0 表示当前集",
                    Map.of("episodeNumber", integer(), "title", string()), List.of("episodeNumber", "title")));
                tools.add(definition("create_empty_episode", "仅在用户明确要求新建一个空白分集时使用。给出新项目故事并要求写成一集时，用 start_project_idea。title 留空使用默认集名",
                    Map.of("title", string()), List.of("title")));
                tools.add(definition("episode_script", """
                    操作剧本。WRITE 按设定原创并保存到当前空白集，brief 可补充本会话确定的设定。CONTINUE 承接上一集，target 为 CURRENT 或 APPEND，output 为 SCRIPT 或 SCRIPT_AND_SHOTS，可指定 title、shotCount。
                    REVISE 整理当前正文成待审稿。SAVE_DRAFT 用 draftId 采纳本集剧本草案。SAVE_REPLY 保存本会话、本集已完成回复的剧本正文。replyRunId 可选，默认最近一条文字回复。旧回复正文边界不清时，用 text 逐字选取完整剧本。用户指哪版不清楚时先问清楚。明确要求覆盖已有正文时传读取到的 storyRevision。
                    """, Map.of("action", Map.of("type", "string", "enum", List.of("WRITE", "CONTINUE", "REVISE", "SAVE_DRAFT", "SAVE_REPLY")),
                        "brief", string(), "target", Map.of("type", "string", "enum", List.of("CURRENT", "APPEND")),
                        "output", Map.of("type", "string", "enum", List.of("SCRIPT", "SCRIPT_AND_SHOTS")),
                        "title", string(), "shotCount", integer(), "draftId", string(), "replyRunId", string(), "text", string(),
                        "storyRevision", Map.of("type", "integer", "minimum", 0)), List.of("action")));
                tools.add(definition("continue_episode",
                    "旧会话的续写工具。新请求使用 episode_script 的 CONTINUE。",
                    Map.of("target", Map.of("type", "string", "enum", List.of("APPEND", "CURRENT")),
                        "title", string(), "shotCount", integer(),
                        "output", Map.of("type", "string", "enum", List.of("SCRIPT", "SCRIPT_AND_SHOTS"))),
                    List.of("target", "title", "shotCount")));
            }
            tools.add(definition("delegate_child", "基于本集已有正文派发待审草案。整理剧本并拆分镜用 SCRIPT_AND_STORYBOARD。shotCount 填用户指定的镜数。创作空白集请使用 episode_script", Map.of(
                "role", Map.of("type", "string", "enum", List.of("SCRIPT","STORYBOARD","SCRIPT_AND_STORYBOARD")), "instruction", string(), "shotCount", integer()),
                List.of("role","instruction")));
            tools.add(definition("await_child", "等待本集的创作任务，返回摘要和引用，不能读取完整产物", Map.of("id", string()), List.of("id")));
        } else {
            tools.add(definition("read_input", "读取当前子任务冻结的原文或剧本与相关资产", Map.of(), List.of()));
            tools.add(definition("read_previous", "读取同输入版本的上一版产物", Map.of(), List.of()));
            tools.add(definition("submit_draft", "校验并保存完整草稿，失败时根据 error 修复后再提交", Map.of("draft", Map.of("type","object")), List.of("draft")));
        }
        return List.copyOf(tools);
    }

    Outcome execute(Context c, String callId, String name, JsonNode args) {
        var spec = definitions(c).stream().map(t -> (Map<?,?>) t.get("function"))
            .filter(f -> f.get("name").equals(name)).findFirst().orElseThrow(() -> ApiException.badRequest("当前角色不能使用工具 " + name));
        var params = (Map<?,?>) spec.get("parameters");
        var properties = (Map<?,?>) params.get("properties");
        var required = (List<?>) params.get("required");
        if (args == null || !args.isObject() || !required.stream().allMatch(key -> args.has(key.toString())))
            throw ApiException.badRequest("工具参数字段不完整或包含未知字段");
        for (var fields = args.fieldNames(); fields.hasNext();) {
            if (!properties.containsKey(fields.next())) throw ApiException.badRequest("工具参数包含未知字段");
        }
        for (var key : properties.keySet()) {
            var value = args.get(key.toString());
            if (value == null) continue;
            if (name.equals("generate_image") && (key.equals("recipeVersionId") && value.isNull()
                || key.equals("parameters") && args.path("recipeVersionId").asText("").isBlank())) continue;
            String type = ((Map<?,?>) properties.get(key)).get("type").toString();
            if (type.equals("string") && !value.isTextual() || type.equals("object") && !value.isObject()
                || type.equals("integer") && (!value.isIntegralNumber() || !value.canConvertToInt()))
                throw ApiException.badRequest("工具参数 " + key + " 类型错误");
        }
        if(name.equals("read_tool_result")) return Outcome.data(contexts.readResult(c.user(),c.id(),args.path("callId").asText(),args.path("offset").asInt(),args.path("limit").asInt()));
        if(name.equals("read_history")) return Outcome.data(contexts.readHistory(c.user(),c.id(),args.path("through").asInt(),args.path("offset").asInt(),args.path("limit").asInt()));
        if (name.equals("load_skill")) {
            String id = args.path("id").asText();
            var snapshot = jsonValue(c.run().get("skill_snapshot",String.class)).path(id);
            SkillDirectory.Skill skill;
            if (snapshot.isMissingNode()) {
                // Runs created before V21 retain the old hash check rather than loading changed instructions.
                skill = skills.read(c.user(),id);
                if (!jsonValue(c.run().get("skill_versions",String.class)).path(id).asText().equals(skill.version()))
                    throw ApiException.conflict("该 Skill 不在本轮快照中，请在新运行中使用");
            } else {
                try { skill = json.treeToValue(snapshot,SkillDirectory.Skill.class); }
                catch (java.io.IOException invalid) { throw new IllegalStateException(invalid); }
            }
            if (!skill.roles().contains(c.role())) throw ApiException.badRequest("当前角色不能加载该 Skill");
            return Outcome.data(Map.of("id", skill.id(), "version", skill.version(), "content", skill.content(),
                "operations", skill.id().equals("workbench") ? WorkbenchSkills.catalog() : List.of()));
        }
        if (name.equals("get_status")) {
            if (c.episode() != null) return Outcome.data(Map.of("episodeWorkflow", workflow.plan(c.user(), c.episode()),
                "creative", creative.episodeSummary(c.user(), c.episode(), c.project())));
            if (c.project() == null) return Outcome.data(Map.of("message", "请先选择项目或分集"));
            scope.personalProject(c.user(), c.project());
            var project = db.fetchOne("select name from project where id=? and user_id=?", c.project(), c.user());
            var episodeList = db.fetch("""
                select id as "episodeId",episode_index as "episodeNumber",title,
                    char_length(story_content) as "storyCharacters"
                from episode where project_id=? and user_id=? order by episode_index desc limit 50
                """, c.project(), c.user()).intoMaps();
            return Outcome.data(Map.of("projectId", c.project(), "name", project.get("name"),
                "episodes", episodeList, "creative", creative.project(c.user(), c.project())));
        }
        if (name.equals("read_episode_story")) return Outcome.data(readEpisodeStory(c, args));
        if (name.equals("list_skills")) return Outcome.data(skills.list(c.user(),null));
        if (name.equals("read_skill")) return Outcome.data(skills.read(c.user(),args.path("id").asText()));
        if (explicitDiscussion(c.run().get("instruction", String.class)) && isWriteTool(name, args))
            throw ApiException.badRequest("用户这一轮只想讨论或查询，请直接回答");
        if (name.equals("start_project_idea")) {
            String idea = c.run().get("instruction", String.class);
            if (idea.strip().length() < 10) throw ApiException.badRequest("请提供至少 10 字的故事想法");
            var reply = workbench.startProjectIdea(c.user(), c.project(), childKey(c, name), idea);
            return new Outcome(reply, reply, false, true);
        }
        if (name.equals("episode_script")) return episodeScript(c, args);
        if (name.equals("create_empty_episode")) {
            String title = args.path("title").asText();
            guardEmptyEpisode(c.run().get("instruction", String.class));
            var created = episodes.create(c.user(), c.project(), title.isBlank() ? null : title);
            var reply = AgentResult.destination(Long.toString(c.project()), created.id(),
                "已新建第 " + created.index() + " 集《" + created.title() + "》");
            return new Outcome(reply, reply, false, true);
        }
        if (name.equals("rename_episode")) {
            var row = resolveEpisode(c, args.path("episodeNumber").asInt(), false);
            long id = row.get("id", Long.class);
            String title = TextInput.name(args.path("title").asText(), "集名");
            if (!c.run().get("instruction", String.class).contains(title))
                throw ApiException.badRequest("改名时请使用用户本轮提供的集名");
            if (!title.equals(row.get("title"))) episodes.update(c.user(), id, title, null, null);
            var reply = AgentResult.destination(Long.toString(c.project()), Long.toString(id), "已将第 "
                + row.get("episode_index") + " 集改名为《" + title + "》");
            return new Outcome(reply, reply, false, false);
        }
        if (!Set.of("continue_episode", "delegate_child", "await_child", "get_image_context", "generate_image").contains(name)) requireSkill(c);
        if (name.equals("get_image_context")) {
            if (c.project() == null) throw ApiException.badRequest("请先打开项目");
            var type = ImageExperience.TargetType.valueOf(args.path("targetType").asText());
            String target = args.path("target").asText();
            if (type != ImageExperience.TargetType.SHOT && target.matches("id:[1-9][0-9]{0,18}")) {
                long targetId = Long.parseLong(target.substring(3));
                imageTarget(c, type, targetId);
                return Outcome.data(experience.context(c.user(), type, targetId));
            }
            var row = type == ImageExperience.TargetType.SHOT
                ? db.fetchOne("select id from shot where project_id=? and episode_id=? and user_id=? and seq::text=?", c.project(), c.episode(), c.user(), target)
                : db.fetchOne("select id from " + (type == ImageExperience.TargetType.CHARACTER ? "character_asset" : "scene_asset")
                    + " where project_id=? and user_id=? and name=?", c.project(), c.user(), target);
            if (row == null) throw ApiException.notFound();
            return Outcome.data(experience.context(c.user(), type, row.get(0, Long.class)));
        }
        if (name.equals("generate_image")) {
            String original = c.run().get("instruction", String.class);
            if (!original.matches("(?s).*(?:生成|出图|重画|重出|纠正|修改|改图|调整|太|一点).*") || original.contains("不要生成"))
                throw ApiException.badRequest("用户未要求生成或纠正图片");
            var type = ImageExperience.TargetType.valueOf(args.path("targetType").asText());
            long target = Long.parseLong(args.path("targetId").asText());
            imageTarget(c, type, target);
            if (!db.fetchExists(db.selectOne().from("agent_tool_call").where("run_id=? and name='get_image_context' and result->>'ok'='true' and result->'data'->>'targetId'=? and result->'data'->>'targetType'=?",
                c.id(), Long.toString(target), type.name()))) throw ApiException.badRequest("请先读取该素材的图片上下文");
            var parameters = new java.util.LinkedHashMap<String, String>();
            UUID recipeVersion = references.recipeForRun(c.id(), type, optionalUuid(args.path("recipeVersionId").asText("")));
            if (recipeVersion != null) args.path("parameters").fields().forEachRemaining(entry -> {
                if (!entry.getValue().isTextual()) throw ApiException.badRequest("配方槽位只能填写文字");
                parameters.put(entry.getKey(), entry.getValue().asText());
            });
            UUID key = UUID.nameUUIDFromBytes((c.id() + ":image:" + type + ":" + target).getBytes(StandardCharsets.UTF_8));
            var made = imageCreation.create(c.user(), new ImageCreationService.Request(key, type, target,
                args.path("sourceTaskId").asText().isBlank() ? null : Long.parseLong(args.path("sourceTaskId").asText()),
                args.path("instruction").asText(), recipeVersion, parameters));
            var reply = new AgentResult(WorkbenchSkills.Skill.GENERATE, "已按要求提交图片候选。生成后可在工作区查看，也可以在这里告诉我是否满意。",
                List.of("创作记录 " + made.id()), null, null, made.taskId(), null, null);
            return new Outcome(made, reply, false, false);
        }
        if (Set.of("evaluate_image", "remember_image_preference", "save_image_recipe").contains(name)) {
            UUID id = UUID.fromString(args.path("id").asText());
            var row = db.fetchOne("select project_id,target_type,target_id from image_creation where id=? and user_id=?", id, c.user());
            if (row == null) throw ApiException.notFound();
            var type = ImageExperience.TargetType.valueOf(row.get("target_type", String.class));
            imageTarget(c, type, row.get("target_id", Long.class));
            String original = c.run().get("instruction", String.class);
            if (name.equals("evaluate_image")) {
                var decision = ImageExperience.Decision.valueOf(args.path("decision").asText());
                boolean negative = original.matches("(?s).*(?:不满意|不喜欢|不要这|不行).*");
                if (!(negative || original.matches("(?s).*(?:满意|喜欢|就用这|这(?:张|版).*可以).*"))
                    || negative != (decision == ImageExperience.Decision.REJECTED)) throw ApiException.badRequest("用户未明确给出该结果评价");
                return Outcome.data(experience.decide(c.user(), id, decision));
            }
            if (name.equals("remember_image_preference")) {
                if (!original.matches("(?s).*(?:记住|保存.*偏好|记为.*偏好).*")) throw ApiException.badRequest("用户未要求记住偏好");
                var range = ImageExperience.Scope.valueOf(args.path("scope").asText());
                if (range == ImageExperience.Scope.USER && !original.matches("(?s).*(?:个人|所有项目|跨项目|记住我|我的偏好).*"))
                    throw ApiException.badRequest("个人偏好需要用户明确要求跨项目使用");
                return Outcome.data(experience.remember(c.user(), id, new ImageExperience.Remember(range, args.path("rule").asText())));
            }
            if (!original.contains("配方") || !original.matches("(?s).*(?:保存|沉淀|新增|创建).*")) throw ApiException.badRequest("用户未要求保存创作配方");
            UUID key = UUID.nameUUIDFromBytes((c.id() + ":recipe:" + id).getBytes(StandardCharsets.UTF_8));
            return Outcome.data(experience.saveRecipe(c.user(), new ImageExperience.SaveRecipe(key, null, 0, type,
                args.path("name").asText(), args.path("template").asText(), id)));
        }
        if (name.equals("save_skill")) {
            String original = c.run().get("instruction",String.class).toLowerCase(java.util.Locale.ROOT);
            if (!(original.contains("skill") || original.contains("技能")) || !original.matches("(?s).*(?:新增|创建|修改|更新|保存|编辑).*"))
                throw ApiException.badRequest("用户未要求新增或修改 Skill");
            var saved = skills.save(c.user(),args.path("id").asText(),args.path("expectedVersion").asText(),args.path("document").asText());
            var reply = AgentResult.note(WorkbenchSkills.Skill.WORKSPACE,"已保存 Skill《"+saved.id()+"》，新运行可使用该版本",
                List.of("文件 "+saved.location(),"版本 "+saved.version()));
            return new Outcome(Map.of("id",saved.id(),"version",saved.version(),"location",saved.location(),"message",reply.message()),reply,false,false);
        }
        if (name.equals("continue_episode")) {
            return continueEpisode(c, args);
        }
        if (name.equals("execute_action")) {
            return executeAction(c, args.path("instruction").asText());
        }
        if (name.equals("delegate_child")) {
            if (c.episode() == null) throw ApiException.badRequest("请先打开要创作的一集");
            String role = args.path("role").asText();
            if (!Set.of("SCRIPT","STORYBOARD","SCRIPT_AND_STORYBOARD").contains(role)) throw ApiException.badRequest("只能派发剧本或分镜子 Agent");
            String original = c.run().get("instruction", String.class);
            if (!original.matches("(?s).*(?:剧本|脚本|分镜|继续).*") ) throw ApiException.badRequest("用户未要求该创作任务");
            if (!role.equals("SCRIPT") && !original.contains("分镜") && !AgentIntentRouter.isContinue(original))
                throw ApiException.badRequest("用户未要求规划分镜");
            if (role.equals("SCRIPT_AND_STORYBOARD")) return scriptAndStoryboardDrafts(c, shotCount(args));
            UUID key = childKey(c, role);
            int shotCount = shotCount(args);
            UUID scriptId = null;
            if (role.equals("STORYBOARD")) {
                var script = db.fetchOne("""
                    select t.id,t.state,t.error from creative_turn t join creative_session s on s.id=t.session_id
                    where s.role='SCRIPT' and s.project_id=? and s.episode_id=? and t.request_key=?
                    """, c.project(), c.episode(), childKey(c, "SCRIPT"));
                if (script != null) {
                    String state = script.get("state", String.class);
                    if (List.of("QUEUED", "RUNNING").contains(state)) return new Outcome(null, null, true, false);
                    if (!state.equals("READY")) throw ApiException.conflict("本轮剧本草案未完成：" + script.get("error", String.class));
                    scriptId = script.get("id", UUID.class);
                }
            }
            var turn = role.equals("SCRIPT") ? creative.script(c.user(), c.episode(), c.project(), key, args.path("instruction").asText())
                : creative.storyboard(c.user(), c.episode(), c.project(), key, scriptId, args.path("instruction").asText(),
                    shotCount == 0 ? null : shotCount);
            var reply = AgentResult.note(role.equals("SCRIPT") ? WorkbenchSkills.Skill.STORY : WorkbenchSkills.Skill.SHOT,
                role.equals("SCRIPT") ? "已派发剧本子 Agent" : "已派发分镜子 Agent", List.of("产物引用 " + turn.id(), "子会话 " + turn.sessionId()));
            return new Outcome(Map.of("id",turn.id(),"sessionId",turn.sessionId(),"state",turn.state(),"message",reply.message()), reply, false, false);
        }
        if (name.equals("await_child")) {
            var row = db.fetchOne("""
                select t.id,t.state,t.summary,t.error,s.episode_id,s.project_id from creative_turn t
                join creative_session s on s.id=t.session_id join project p on p.id=s.project_id
                where t.id=? and p.user_id=? and s.episode_id=? and s.project_id=?
                """, UUID.fromString(args.path("id").asText()), c.user(), c.episode(), c.project());
            if (row == null) throw ApiException.notFound();
            String state = row.get("state", String.class);
            if (List.of("QUEUED","RUNNING").contains(state)) return new Outcome(null, null, true, false);
            if (!List.of("READY","APPLIED").contains(state)) throw ApiException.conflict("子任务未完成：" + row.get("error", String.class));
            return Outcome.data(Map.of("id",row.get("id", UUID.class),"state",state,"summary",row.get("summary", String.class)));
        }
        if (name.equals("read_input")) return Outcome.data(creative.childInput(c.user(), c.turn()));
        if (name.equals("read_previous")) return Outcome.data(creative.childPrevious(c.user(), c.turn()));
        if (name.equals("submit_draft")) {
            if (!db.fetchExists(db.selectOne().from("agent_tool_call").where("run_id=? and name='read_input' and result->>'ok'='true'", c.id())))
                throw ApiException.badRequest("请先通过 read_input 读取本轮输入");
            var saved = creative.publishDraft(c.user(), c.turn(), c.creativeLease(), args.path("draft"));
            return new Outcome(Map.of("id",saved.id(),"state",saved.state(),"summary",saved.summary()), null, false, true);
        }
        throw ApiException.badRequest("工具不可用");
    }

    private Outcome continueEpisode(Context c, JsonNode args) {
        String original = c.run().get("instruction", String.class);
        boolean append = switch (args.path("target").asText(c.episode() == null ? "APPEND" : "CURRENT")) {
            case "APPEND" -> true;
            case "CURRENT" -> false;
            default -> throw ApiException.badRequest("续写目标须为 APPEND 或 CURRENT");
        };
        if (append && explicitlyKeepsCurrentEpisode(original))
            throw ApiException.badRequest("用户要求使用现有分集，请选择 CURRENT");
        if (original.matches("(?s).*(?:先给(?:我)?(?:一份)?草案|别直接应用|不要应用|不要写入).*"))
            throw ApiException.badRequest("用户要求先审阅草案，请不要直接写入分集");
        if (!append && c.episode() == null) throw ApiException.badRequest("请选择要续写的空白分集");
        int shotCount = shotCount(args);
        var explicitCount = java.util.regex.Pattern.compile("(\\d{1,3}|[一二两三四五六七八九十])\\s*(?:个)?\\s*(?:分镜|镜头|画面)")
            .matcher(original);
        if (shotCount == 0 && explicitCount.find()) {
            String count = explicitCount.group(1);
            int digit = "一二三四五六七八九十".indexOf(count);
            shotCount = digit >= 0 ? digit + 1 : count.equals("两") ? 2 : Integer.parseInt(count);
            if (shotCount > 300) throw ApiException.badRequest("分镜数量最多为 300");
        }
        boolean skipShots = original.matches("(?s).*(?:别|先不|不要|不用|无需)\\s*(?:再)?\\s*(?:拆镜|拆分镜|规划分镜|做分镜).*");
        String output = args.path("output").asText("SCRIPT");
        boolean planShots = switch (output) {
            case "SCRIPT", "SCRIPT_AND_SHOTS" -> !skipShots
                && (output.equals("SCRIPT_AND_SHOTS") || shotCount > 0 || requestsContinuation(original));
            default -> throw ApiException.badRequest("output 须为 SCRIPT 或 SCRIPT_AND_SHOTS");
        };
        var progress = creative.continueEpisode(c.user(), c.project(), c.id(), append ? null : c.episode(),
            args.path("title").asText(), planShots, planShots ? shotCount : 0, original);
        var reply = AgentResult.destination(Long.toString(c.project()), progress.episodeId(),
            "《" + progress.title() + "》" + progress.progress());
        return new Outcome(Map.of("episodeId", progress.episodeId(), "state", progress.turn().state(),
            "summary", progress.progress(), "id", progress.turn().id()), reply, !progress.finished(), progress.finished());
    }

    private Outcome episodeScript(Context c, JsonNode args) {
        String action = args.path("action").asText();
        if (action.equals("CONTINUE")) return continueEpisode(c, args);
        if (c.episode() == null) throw ApiException.badRequest("请打开要保存或整理剧本的分集");
        String instruction = c.run().get("instruction", String.class);
        if (action.equals("REVISE")) {
            var draft = creative.script(c.user(), c.episode(), c.project(), childKey(c, "SCRIPT"), instruction);
            return scriptProgress(c, draft, "正在整理剧本", "剧本草案已就绪，待审阅");
        }
        requireScriptSaveRequest(instruction);
        if (action.equals("WRITE")) {
            String brief = args.path("brief").asText().strip();
            var draft = creative.originalScript(c.user(), c.project(), c.episode(), c.id(), instruction,
                brief.isEmpty() ? instruction : brief);
            return scriptProgress(c, draft, "正在按设定创作剧本", "已保存原创剧本");
        }
        var revision = args.get("storyRevision");
        Long expectedRevision = revision == null ? null : revision.longValue();
        if (expectedRevision != null && (expectedRevision < 0 || !instruction.matches("(?s).*(?:替换|覆盖|改成|换成).*")))
            throw ApiException.badRequest("替换正文需要用户明确要求");
        UUID sourceId = switch (action) {
            case "SAVE_DRAFT" -> {
                UUID draftId = UUID.fromString(args.path("draftId").asText());
                creative.saveScriptDraft(c.user(), c.project(), c.episode(), draftId, expectedRevision);
                yield draftId;
            }
            case "SAVE_REPLY" -> {
                var reply = savedReply(c, args);
                creative.saveReplyScript(c.user(), c.project(), c.episode(), reply.text(), expectedRevision);
                yield reply.runId();
            }
            default -> throw ApiException.badRequest("未知剧本操作");
        };
        var reply = AgentResult.destination(Long.toString(c.project()), Long.toString(c.episode()), "已保存到本集正文");
        return new Outcome(Map.of("message", reply.message(), "episodeId", c.episode(), "sourceId", sourceId, "action", action),
            reply, false, true);
    }

    private Outcome scriptProgress(Context c, CreativeWorkflows.CreativeTurn draft, String pending, String complete) {
        var state = draft.state();
        boolean waiting = state == CreativeWorkflows.CreativeState.QUEUED || state == CreativeWorkflows.CreativeState.RUNNING;
        if (!waiting && state != CreativeWorkflows.CreativeState.READY)
            throw ApiException.conflict("剧本未完成：" + draft.error());
        if (!draft.current()) throw ApiException.conflict("本集正文已变化，请核对当前版本");
        var reply = AgentResult.destination(Long.toString(c.project()), Long.toString(c.episode()), waiting ? pending : complete);
        return waiting ? new Outcome(null, reply, true, false)
            : new Outcome(Map.of("id", draft.id(), "message", reply.message(), "summary", draft.summary()), reply, false, true);
    }

    private record SavedReply(UUID runId, String text) {}

    private SavedReply savedReply(Context c, JsonNode args) {
        UUID reference = optionalUuid(args.path("replyRunId").asText());
        var row = db.fetchOne("""
            select r.id, call.response->>'content' as body
            from agent_run r join agent_chat_message m on m.agent_run_id=r.id
            join agent_model_call call on call.run_id=r.id and call.round=r.model_rounds
            where r.id<>? and r.session_id=? and r.user_id=? and r.project_id=? and r.episode_id=?
              and r.role='MAIN' and r.state='DONE' and call.state='DONE'
              and (cast(? as uuid) is null or r.id=?)
              and not jsonb_exists(call.response, 'tool_calls') and btrim(call.response->>'content')<>''
            order by m.id desc limit 1
            """, c.id(),
            c.run().get("session_id", UUID.class), c.user(), c.project(), c.episode(), reference, reference);
        if (row == null) throw ApiException.badRequest("当前分集的这段对话里还没有可保存的助手回复");
        String body = row.get("body", String.class).strip();
        String selection = args.path("text").asText().strip();
        return new SavedReply(row.get("id", UUID.class), ScreenplayReply.extract(body, selection));
    }

    private void requireScriptSaveRequest(String instruction) {
        if (instruction.matches("(?s).*(?:不要|不用|无需|先不|别|暂不)\\s*(?:直接)?\\s*(?:覆盖正文|保存|写入|落盘|操作工作台).*")
            || instruction.matches("(?s).*(?:先给(?:我)?(?:一份)?草案|只在聊天里|仅在聊天里|先在聊天里).*")
            || !instruction.matches("(?s).*(?:保存|存到|存进|存下|写入|写到|写进|填入|填上|填到|落盘|贴进|设为正文|用作正文|采用|采纳|替换|覆盖|换成).*"))
            throw ApiException.badRequest("把剧本写入分集需要用户明确要求保存");
    }

    private void requireSkill(Context c) {
        if (!db.fetchExists(db.selectOne().from("agent_tool_call").where(
            "run_id=? and name='load_skill' and result->>'ok'='true'", c.id())))
            throw ApiException.badRequest("请先加载适用于当前角色的 Skill");
    }

    private UUID childKey(Context c, String role) {
        return UUID.nameUUIDFromBytes((c.id() + ":delegate_child:" + role).getBytes(StandardCharsets.UTF_8));
    }

    private Outcome scriptAndStoryboardDrafts(Context c, int count) {
        String instruction = c.run().get("instruction", String.class);
        var script = creative.script(c.user(), c.episode(), c.project(), childKey(c, "SCRIPT"), instruction);
        if (script.state() == CreativeWorkflows.CreativeState.QUEUED || script.state() == CreativeWorkflows.CreativeState.RUNNING)
            return new Outcome(null, AgentResult.note(WorkbenchSkills.Skill.STORY, "正在整理剧本草案", List.of()), true, false);
        if (script.state() != CreativeWorkflows.CreativeState.READY) throw ApiException.conflict("剧本草案未完成：" + script.error());
        var board = creative.storyboard(c.user(), c.episode(), c.project(), childKey(c, "STORYBOARD"), script.id(), instruction,
            count == 0 ? null : count);
        if (board.state() == CreativeWorkflows.CreativeState.QUEUED || board.state() == CreativeWorkflows.CreativeState.RUNNING)
            return new Outcome(null, AgentResult.note(WorkbenchSkills.Skill.SHOT, "剧本草案已就绪，正在规划分镜草案", List.of()), true, false);
        if (board.state() != CreativeWorkflows.CreativeState.READY) throw ApiException.conflict("分镜草案未完成：" + board.error());
        var reply = AgentResult.note(WorkbenchSkills.Skill.SHOT, "剧本与分镜草案已就绪，待审阅", List.of(script.summary(), board.summary()));
        return new Outcome(Map.of("scriptId", script.id(), "storyboardId", board.id(), "message", reply.message()), reply, false, true);
    }

    private int shotCount(JsonNode args) {
        int count = args.path("shotCount").asInt();
        if (count < 0 || count > 300) throw ApiException.badRequest("分镜数量须为 1 至 300，未指定时填 0");
        return count;
    }

    private Outcome executeAction(Context c, String instruction) {
        authorize(c.run().get("instruction", String.class), instruction);
        if (references.forRun(c.id()).stream().anyMatch(reference -> reference.kind() == AgentReferences.Kind.RECIPE)) {
            if (WorkbenchSkills.isStoryToImages(instruction))
                throw ApiException.badRequest("请先拆镜，再使用配方逐镜出图");
            if (!AgentIntentRouter.isContinue(instruction)) {
                var command = WorkbenchSkills.route(instruction);
                if (command.action() == WorkbenchSkills.Action.GENERATE_ASSET
                    || command.action() == WorkbenchSkills.Action.MISSING_IMAGES
                    || command.action() == WorkbenchSkills.Action.GENERATE_SHOT && "分镜图".equals(command.text(2)))
                    throw ApiException.badRequest("请用 generate_image 按镜头或素材提交包含配方的出图");
            }
        }
        return workbenchAction(c, instruction);
    }

    Outcome workbenchAction(Context c, String instruction) {
        UUID key = UUID.nameUUIDFromBytes((c.id() + ":execute_action:" + instruction).getBytes(StandardCharsets.UTF_8));
        UUID conversation = c.run().get("session_id", UUID.class);
        String command = instruction;
        if (c.project() != null && confirmsPlanWithoutId(instruction)) {
            var reviewed = db.fetchOne("""
                select result->>'projectPlanId' from agent_chat_message
                where conversation_id=? and project_id=? and result->>'projectId'=?
                  and result->>'projectPlanId' is not null and error is null
                  and agent_run_id is distinct from cast(? as uuid)
                order by id desc limit 1
                """, conversation, c.project(), c.project().toString(), c.id());
            if (reviewed != null) command = "确认分集草案 " + reviewed.get(0, String.class);
        }
        var input = new ChatInput(c.run().get("request_key", UUID.class), instruction, c.project(), c.episode(), List.of());
        var reply = commands.run(c.user(), conversation, input, key, command);
        return new Outcome(reply, reply, false, reply.projectPlanId() != null || Boolean.TRUE.equals(reply.videoPreview())
            || WorkbenchSkills.isStoryToImages(instruction.strip().replaceFirst("^请\\s*", "").replaceFirst("[。！!]+$", "")));
    }

    private void imageTarget(Context c, ImageExperience.TargetType type, long id) {
        var row = experience.target(c.user(), type, id);
        if (!Objects.equals(c.project(), row.get("project_id", Long.class))) throw ApiException.notFound();
        if (type == ImageExperience.TargetType.SHOT && !db.fetchExists(db.selectOne().from("shot").where("id=? and episode_id=?", id, c.episode())))
            throw ApiException.notFound();
    }

    private UUID optionalUuid(String value) { return value.isBlank() ? null : UUID.fromString(value); }

    private Record resolveEpisode(Context c, int episodeNumber, boolean latestAtProject) {
        scope.personalProject(c.user(), c.project());
        Record row;
        if (episodeNumber > 0) {
            row = db.fetchOne("select * from episode where project_id=? and user_id=? and episode_index=?",
                c.project(), c.user(), episodeNumber);
        } else if (episodeNumber == 0 && c.episode() != null) {
            row = db.fetchOne("select * from episode where project_id=? and user_id=? and id=?", c.project(), c.user(), c.episode());
        } else if (latestAtProject && (episodeNumber == 0 || episodeNumber == -1 && c.episode() != null)) {
            row = db.fetchOne("""
                select * from episode where project_id=? and user_id=?
                and (cast(? as bigint) is null or episode_index < (select episode_index from episode where id=?))
                order by episode_index desc limit 1
                """, c.project(), c.user(), c.episode(), c.episode());
        } else {
            throw ApiException.badRequest("请指定当前项目的集号");
        }
        if (row == null) throw ApiException.notFound();
        return row;
    }

    private Map<String, Object> readEpisodeStory(Context c, JsonNode args) {
        var row = resolveEpisode(c, args.path("episodeNumber").asInt(), true);
        String story = row.get("story_content", String.class);
        int offset = args.path("offset").asInt();
        int length = story.codePointCount(0, story.length());
        if (offset < 0 || offset > length) throw ApiException.badRequest("正文偏移超出范围");
        int end = Math.min(offset + 4000, length);
        return Map.of("episodeNumber", row.get("episode_index"), "title", row.get("title"), "storyRevision", row.get("story_revision"),
            "story", story.substring(story.offsetByCodePoints(0, offset), story.offsetByCodePoints(0, end)),
            "offset", offset, "nextOffset", end, "complete", end == length);
    }

    private static boolean explicitDiscussion(String instruction) {
        return instruction.matches("(?s).*(?:只(?:需要)?(?:回答|讨论|查询)|只是问一下|先在聊天里说|先了解一下).*")
            || instruction.matches("(?s).*(?:不要|不用|无需|别|先不)\\s*(?:改动任何内容|改任何内容|写入项目|保存任何内容|开始创作|开工|规划分集).*");
    }

    private static boolean isWriteTool(String name, JsonNode args) {
        return switch (name) {
            case "execute_action" -> {
                String command = args.path("instruction").asText();
                if (WorkbenchSkills.isStoryToImages(command) || AgentIntentRouter.isContinue(command)) yield true;
                yield WorkbenchSkills.route(command).action().writes();
            }
            case "start_project_idea", "rename_episode", "create_empty_episode", "episode_script", "continue_episode", "delegate_child", "generate_image", "evaluate_image",
                "remember_image_preference", "save_image_recipe", "save_skill" -> true;
            default -> false;
        };
    }

    static boolean requestsContinuation(String instruction) {
        return instruction.matches("(?s).*(?:续写|剧情|剧本|故事|扩展|接着写|往后写|延续|继续写|接着|接上|承接).*")
            && instruction.matches("(?s).*(?:分镜|拆镜|拆.{0,8}镜头|镜头数|[0-9一二两三四五六七八九十]+\\s*(?:个)?镜).*")
            && !instruction.matches("(?s).*(?:不要|不用|别|先不|无需|不能)\\s*(?:再)?\\s*(?:续写|拆镜|拆分镜|规划分镜).*");
    }

    static boolean requestsNewEpisode(String instruction) {
        return instruction.matches("(?s).*(?:新建|创建|新增|追加|加|写|续|做|来)\\s*(?:个|一|新的一|新|下一|第[0-9一二两三四五六七八九十]+)\\s*(?:个)?\\s*(?:集|话).*|.*(?:下一集|续集).*(?:写|接|讲|做|创作|拆).*")
            && !explicitlyKeepsCurrentEpisode(instruction);
    }

    private static boolean explicitlyKeepsCurrentEpisode(String instruction) {
        return instruction.matches("(?s).*(?:不要|不用|别|先不|无需|不能)\\s*(?:再)?\\s*(?:建|新建|创建|新增|追加|加一集).*");
    }

    private void authorize(String original, String proposed) {
        if (AgentIntentRouter.known(original)) {
            if (original.strip().equals(proposed.strip())) return;
            throw ApiException.badRequest("明确指令不能改写为其他业务操作");
        }
        var command = WorkbenchSkills.route(proposed);
        var action = command.action();
        if (action == WorkbenchSkills.Action.SAVE_STORY && !original.contains(command.text(1).strip()))
            throw ApiException.badRequest("请通过剧本工具创作、续写或保存聊天中的剧本");
        if (action == WorkbenchSkills.Action.NEW_EPISODE) guardEmptyEpisode(original);
        boolean explicit = switch (action) {
            case START_SHORT_DRAMA, START_PROJECT_IDEA -> false;
            case ACCEPT_EPISODE_PLAN -> original.contains("确认") && (command.text(1) == null || original.contains(command.text(1)));
            case CONFIRM_SHOT, CONFIRM_ALL -> original.contains("确认");
            case APPLY_STORYBOARD -> original.contains("应用") || original.contains("采纳");
            case GENERATE_ASSET, MISSING_IMAGES, MISSING_VIDEOS, GENERATE_SHOT, SELECT_FRAME ->
                original.matches("(?s).*(?:生成|出图|重画|重出|首帧).*");
            case RETRY_FAILED -> original.contains("重试");
            default -> true;
        };
        if (!explicit) throw ApiException.badRequest("该操作需要用户明确要求");
    }

    static boolean confirmsPlanWithoutId(String instruction) {
        return instruction.strip().matches("(?:请\\s*)?确认(?:分集草案|分集与素材)[。！？!?]*");
    }

    private void guardEmptyEpisode(String original) {
        if (explicitlyKeepsCurrentEpisode(original)) throw ApiException.badRequest("用户要求保留当前分集");
        if (requestsContinuation(original) || original.matches("(?s).*(?:另外|另起|下一话|下集).*(?:一话|画面|往后|接下来).*"))
            throw ApiException.badRequest("请用剧本工具的 CONTINUE 完成续写");
        if (original.matches("(?s).*(?:写成|创作成|做成|规划成|拍成)\\s*(?:一|1)\\s*(?:集|话).*"))
            throw ApiException.badRequest("用户提供了故事设定并要求创作，请在空项目使用 start_project_idea");
    }
    private Map<String,Object> string() { return Map.of("type","string"); }
    private Map<String,Object> integer() { return Map.of("type","integer"); }
    private JsonNode jsonValue(String text) {
        try { return json.readTree(text); } catch (java.io.IOException invalid) { throw new IllegalStateException(invalid); }
    }
    private Map<String,Object> definition(String name, String description, Map<String,?> fields, List<String> required) {
        return Map.of("type","function","function",Map.of("name",name,"description",description,"parameters",
            Map.of("type","object","properties",fields,"required",required,"additionalProperties",false)));
    }
}
