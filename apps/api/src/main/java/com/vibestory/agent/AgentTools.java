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
import com.vibestory.image.ImageTaskService;
import com.vibestory.image.ImageTaskService.AssetSubmissionState;
import com.vibestory.image.ImageTaskService.AssetType;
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
    private final ImageTaskService imageTasks;
    private final ScopeGuard scope;
    private final EpisodeService episodes;
    private final WorkbenchAgent workbench;
    private final AgentReferences references;
    AgentTools(DSLContext db, ObjectMapper json, WorkbenchCommands commands, CreativeWorkflows creative, EpisodeWorkflow workflow, SkillDirectory skills, AgentContextManager contexts,
               ImageExperience experience, ImageCreationService imageCreation, ImageTaskService imageTasks, ScopeGuard scope, EpisodeService episodes,
               WorkbenchAgent workbench, AgentReferences references) {
        this.db = db; this.json = json; this.commands = commands; this.creative = creative; this.workflow = workflow;
        this.skills = skills;
        this.contexts = contexts;
        this.experience = experience;
        this.imageCreation = imageCreation;
        this.imageTasks = imageTasks;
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
            if (project != null) tools.add(definition("generate_asset_references",
                "用户要求把项目里的人物和场景都生成一下时，用此工具一次提交缺图素材。按资产库选择，勿从剧本猜名。type 默认 ALL，也可选 CHARACTER 或 SCENE。本轮 @ 了素材时只处理引用项。特定配方或重做已有图用 generate_image。",
                Map.of("type", Map.of("type", "string", "enum", List.of("ALL", "CHARACTER", "SCENE"))), List.of()));
            tools.add(definition("get_image_context", "读取本项目的图片、纠正、已确认偏好和配方，无需先加载 Skill。SHOT 填本集镜号，CHARACTER/SCENE 填完整名称", Map.of(
                "targetType", string(), "target", string()), List.of("targetType", "target")));
            if (episode != null) tools.add(definition("read_selected_storyboard_images",
                "读取本集当前选中的分镜图和镜头说明，用于提炼创作配方。shotNumber 省略时读取本集全部选中图。imageId 是选中候选编号，即使没有生图任务也可用。generationPrompt 缺省时按镜头说明提炼，不声称看过图片。",
                Map.of("shotNumber", integer()), List.of()));
            tools.add(definition("generate_image", "按用户要求或已确认的建议生成、纠正图片。目标、原图或配方不清楚时先读取图片上下文，已知时可直接提交。纠正时 sourceTaskId 填原图任务。按默认配置出图时省略 recipeVersionId 和 parameters，画面要求写入 instruction。使用指定配方时填已读版本及其槽位", Map.of(
                "targetType", string(), "targetId", string(), "sourceTaskId", string(), "instruction", string(), "recipeVersionId", string(),
                "parameters", Map.of("type", "object")), List.of("targetType", "targetId", "instruction")));
            tools.add(definition("evaluate_image", "用户明确评价时记录 ACCEPTED 或 REJECTED。id 填 creations 的 UUID，普通候选用 examples 的 taskId，二选一。", Map.of(
                "id", string(), "taskId", string(), "decision", string()), List.of("decision")));
            tools.add(definition("remember_image_preference", "用户要求记住偏好时，将明确满意结果的纠正保存为 TARGET、PROJECT 或 USER 范围的可编辑偏好", Map.of(
                "id", string(), "scope", string(), "rule", string()), List.of("id", "scope", "rule")));
            tools.add(definition("save_image_recipe", "满意选中的分镜图并要求保存时，先读 read_selected_storyboard_images。把相关 imageId 一起放进 imageIds，accept:true，一次保存一条共用配方。指定其他生成结果时用 get_image_context 的 creations.id 或 examples.taskId。三种来源只填一种。模板保留共用画面做法，素材由下次绑定，参数可用 {{lighting}} 等。", Map.of(
                "id", string(), "taskId", string(), "imageIds", Map.of("type", "array", "items", string()),
                "accept", Map.of("type", "boolean"), "name", string(), "template", string()), List.of("name", "template")));
            tools.add(definition("list_skills", "发现共享 Skill 目录中的内置项与个人项，新编辑只对新运行生效", Map.of(), List.of()));
            tools.add(definition("read_skill", "读取 Skill 当前文件用于审阅或编辑，不改变本轮已冻结的执行版本", Map.of("id",string()), List.of("id")));
            tools.add(definition("save_skill", "用户明确要求新增或编辑 Skill 时保存个人文件，expectedVersion 使用读取版本，新建用空字符串", Map.of(
                "id",string(),"document",string(),"expectedVersion",string()), List.of("id","document","expectedVersion")));
            tools.add(definition("get_status", "读取绑定项目 / 集的进度、待审项与产物引用，不返回原文", Map.of(), List.of()));
            tools.add(definition("execute_action", "把用户要求或已确认方案转换为工作台业务指令后执行。已知指令格式可直接调用，不清楚时加载 workbench 查看目录。无需用户复述指令或内部 ID", Map.of("instruction", string()), List.of("instruction")));
            if (project != null && episode == null) {
                tools.add(definition("start_project_idea",
                    "在当前空项目保存故事想法并提交分集草案。idea 可使用原文、会话中已确认或用户委托拟定的设定，省略时使用本轮原话。要求分镜时 output 填 SCRIPT_AND_SHOTS，shotsPerEpisode 填每集镜数；确认草案后自动拆镜。仅要正文用 SCRIPT。仅讨论时不调用。",
                    Map.of("idea", string(), "output", Map.of("type", "string", "enum", List.of("SCRIPT", "SCRIPT_AND_SHOTS")),
                        "shotsPerEpisode", Map.of("type", "integer", "minimum", 1, "maximum", 300)), List.of()));
            }
            if (project != null) {
                tools.add(definition("read_episode_story",
                    "只读剧本正文。episodeNumber 填集号，0 表示当前集（项目概览为最后一集），-1 表示当前集的上一集。offset 从 0 开始",
                    Map.of("episodeNumber", integer(), "offset", integer()), List.of("episodeNumber", "offset")));
                tools.add(definition("rename_episode", "用户要求改集名、确认建议名或委托拟名并修改时，在当前项目内按集号修改。title 可来自用户输入、已确认的建议或本轮受托拟定的名称，无需用户重复集名。episodeNumber 为 0 表示当前集",
                    Map.of("episodeNumber", integer(), "title", string()), List.of("episodeNumber", "title")));
                tools.add(definition("create_empty_episode", "新建空白分集。需要同时创作正文时使用 episode_script，空项目故事起步用 start_project_idea。title 省略或留空使用默认集名",
                    Map.of("title", string()), List.of()));
                tools.add(definition("episode_script", """
                    操作剧本。WRITE 按设定原创并保存到当前空白集。CONTINUE 承接上一集，target 为 CURRENT 或 APPEND，output 为 SCRIPT 或 SCRIPT_AND_SHOTS，可指定 title、shotCount。WRITE、CONTINUE 和 REVISE 都可用 brief 补充本会话已确定的设定与修改要求。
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
            tools.add(definition("delegate_child", "基于本集正文派发待审草案。精简、合并或重排已有镜头用 STORYBOARD，可直接读取冻结的正文和已有镜头，无需先整理剧本。instruction 传完整修改要求；shotCount 填当前目标镜数，可沿用 get_status 的 storyboardRequirements 或根据用户反馈拟定，并说明选择。不可把‘17镜太多’中的17当目标。整理剧本并拆分镜用 SCRIPT_AND_STORYBOARD。空白集原创用 episode_script", Map.of(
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
                || type.equals("boolean") && !value.isBoolean()
                || type.equals("array") && !value.isArray()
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
                "creative", creative.episodeSummary(c.user(), c.episode(), c.project()),
                "storyboardRequirements", creative.storyboardRequirements(c.user(), c.episode())));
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
            String idea = args.path("idea").asText(c.run().get("instruction", String.class));
            Boolean planShots = switch (args.path("output").asText()) {
                case "" -> null;
                case "SCRIPT" -> false;
                case "SCRIPT_AND_SHOTS" -> true;
                default -> throw ApiException.badRequest("output 须为 SCRIPT 或 SCRIPT_AND_SHOTS");
            };
            var followOn = PlanBreakdownRequest.resolve(idea, c.run().get("instruction", String.class), planShots,
                args.has("shotsPerEpisode") ? args.path("shotsPerEpisode").asInt() : null);
            var reply = workbench.startProjectIdea(c.user(), c.project(), childKey(c, name), idea, followOn.enabled(), followOn.shotsPerEpisode());
            return new Outcome(reply, reply, false, true);
        }
        if (name.equals("episode_script")) return episodeScript(c, args);
        if (name.equals("create_empty_episode")) {
            String title = args.path("title").asText();
            guardNewEpisode(c.run().get("instruction", String.class));
            var created = episodes.create(c.user(), c.project(), title.isBlank() ? null : title);
            var reply = AgentResult.destination(Long.toString(c.project()), created.id(),
                "已新建第 " + created.index() + " 集《" + created.title() + "》");
            return new Outcome(reply, reply, false, true);
        }
        if (name.equals("rename_episode")) {
            var row = resolveEpisode(c, args.path("episodeNumber").asInt(), false);
            long id = row.get("id", Long.class);
            String title = TextInput.name(args.path("title").asText(), "集名");
            if (!title.equals(row.get("title"))) episodes.update(c.user(), id, title, null, null);
            var reply = AgentResult.destination(Long.toString(c.project()), Long.toString(id), "已将第 "
                + row.get("episode_index") + " 集改名为《" + title + "》");
            return new Outcome(reply, reply, false, false);
        }
        if (!c.role().equals("MAIN")) requireSkill(c);
        if (name.equals("generate_asset_references")) return generateAssetReferences(c, args);
        if (name.equals("read_selected_storyboard_images")) {
            int shotNumber = args.path("shotNumber").asInt();
            if (shotNumber < 0) throw ApiException.badRequest("镜号不能为负数");
            return Outcome.data(Map.of("images", experience.selectedStoryboardImages(c.user(), c.project(), c.episode(), shotNumber)));
        }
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
            var type = ImageExperience.TargetType.valueOf(args.path("targetType").asText());
            long target = Long.parseLong(args.path("targetId").asText());
            imageTarget(c, type, target);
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
        if (Set.of("evaluate_image", "remember_image_preference", "save_image_recipe").contains(name))
            return imageFeedback(c, name, args);
        if (name.equals("save_skill")) {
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
            if (role.equals("SCRIPT_AND_STORYBOARD")) return scriptAndStoryboardDrafts(c, shotCount(args), args.path("instruction").asText());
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
            var reply = role.equals("STORYBOARD") ? AgentResult.storyboard(c.project(), c.episode(), turn.id(), "已派发分镜子 Agent")
                : AgentResult.note(WorkbenchSkills.Skill.STORY, "已派发剧本子 Agent", List.of("产物引用 " + turn.id(), "子会话 " + turn.sessionId()));
            return new Outcome(Map.of("id",turn.id(),"sessionId",turn.sessionId(),"state",turn.state(),"message",reply.message()), reply, false, false);
        }
        if (name.equals("await_child")) {
            var row = db.fetchOne("""
                select t.id,t.state,t.summary,t.error,s.episode_id,s.project_id,s.role from creative_turn t
                join creative_session s on s.id=t.session_id join project p on p.id=s.project_id
                where t.id=? and p.user_id=? and s.episode_id=? and s.project_id=?
                """, UUID.fromString(args.path("id").asText()), c.user(), c.episode(), c.project());
            if (row == null) throw ApiException.notFound();
            String state = row.get("state", String.class);
            if (List.of("QUEUED","RUNNING").contains(state)) return new Outcome(null, null, true, false);
            if (!List.of("READY","APPLIED").contains(state)) throw ApiException.conflict("子任务未完成：" + row.get("error", String.class));
            var data = Map.of("id",row.get("id", UUID.class),"state",state,"summary",row.get("summary", String.class));
            return new Outcome(data, row.get("role", String.class).equals("STORYBOARD")
                ? AgentResult.storyboard(c.project(), c.episode(), row.get("id", UUID.class), row.get("summary", String.class)) : null, false, false);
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

    private Outcome imageFeedback(Context c, String name, JsonNode args) {
        if (name.equals("save_image_recipe") && args.has("imageIds")) return storyboardRecipe(c, args);
        var decision = switch (name) {
            case "evaluate_image" -> ImageExperience.Decision.valueOf(args.path("decision").asText());
            case "save_image_recipe" -> args.path("accept").asBoolean() ? ImageExperience.Decision.ACCEPTED : null;
            default -> null;
        };
        boolean hasId = !args.path("id").asText().isBlank();
        boolean hasTaskId = !args.path("taskId").asText().isBlank();
        if (hasId == hasTaskId) throw ApiException.badRequest("请选择一个图片来源：创作记录 id 或已完成候选的 taskId");
        Record row;
        UUID id = null;
        Long taskId = null;
        if (hasTaskId) {
            taskId = Long.parseLong(args.path("taskId").asText());
            row = db.fetchOne("""
                select target_type,target_id from task where id=? and user_id=? and project_id=? and type in ('IMAGE','ASSET_IMAGE')
                """, taskId, c.user(), c.project());
        } else {
            try { id = UUID.fromString(args.path("id").asText()); }
            catch (IllegalArgumentException invalid) {
                throw ApiException.badRequest("id 需要创作记录的 UUID。普通候选请用 get_image_context 的 examples.taskId；镜头 ID 不可作为图片来源");
            }
            row = db.fetchOne("select target_type,target_id from image_creation where id=? and user_id=?", id, c.user());
        }
        if (row == null) throw ApiException.notFound();
        var type = ImageExperience.TargetType.valueOf(row.get("target_type", String.class));
        imageTarget(c, type, row.get("target_id", Long.class));
        if (name.equals("remember_image_preference")) {
            var range = ImageExperience.Scope.valueOf(args.path("scope").asText());
            return Outcome.data(experience.remember(c.user(), id, new ImageExperience.Remember(range, args.path("rule").asText())));
        }
        ImageExperience.Creation feedback = taskId != null ? experience.feedbackForTask(c.user(), taskId, decision)
            : decision == null ? null : experience.decide(c.user(), id, decision);
        if (name.equals("evaluate_image")) return Outcome.data(feedback);
        if (feedback != null) id = feedback.id();
        UUID key = UUID.nameUUIDFromBytes((c.id() + ":recipe:" + id).getBytes(StandardCharsets.UTF_8));
        var saved = experience.saveRecipe(c.user(), new ImageExperience.SaveRecipe(key, null, 0, type,
            args.path("name").asText(), args.path("template").asText(), id));
        var slots = saved.versions().getFirst().slots();
        var details = slots.isEmpty() ? List.<String>of() : List.of("复用时可填写：" + String.join("、", slots));
        var reply = AgentResult.note(WorkbenchSkills.Skill.ASSET, "已保存创作配方《" + saved.name() + "》。输入 @ 可选用此配方。", details);
        return new Outcome(saved, reply, false, args.path("accept").asBoolean());
    }

    private Outcome storyboardRecipe(Context c, JsonNode args) {
        if (c.episode() == null) throw ApiException.badRequest("请先打开分集再保存选中分镜的配方");
        if (args.has("id") || args.has("taskId")) throw ApiException.badRequest("选中分镜图请只传 imageIds");
        if (!args.path("accept").asBoolean()) throw ApiException.badRequest("选中分镜图保存配方需要用户明确表示满意");
        var ids = new java.util.LinkedHashSet<String>();
        for (var id : args.path("imageIds")) {
            if (!id.isTextual() || !id.asText().matches("[1-9][0-9]{0,18}") || !ids.add(id.asText()) || ids.size() > 300)
                throw ApiException.badRequest("请使用当前分集选中图的 imageId，每张图只填一次，最多 300 张");
        }
        UUID key = UUID.nameUUIDFromBytes((c.id() + ":storyboard-recipe").getBytes(StandardCharsets.UTF_8));
        var saved = experience.saveStoryboardRecipe(c.user(), c.project(), c.episode(), key, ids,
            args.path("name").asText(), args.path("template").asText());
        var details = new ArrayList<String>();
        details.add("来源：第 " + String.join("、", saved.sources().stream().map(source -> Integer.toString(source.shotNumber())).toList()) + " 镜的选中图");
        var slots = saved.recipe().versions().getFirst().slots();
        if (!slots.isEmpty()) details.add("复用时可填写：" + String.join("、", slots));
        var reply = AgentResult.note(WorkbenchSkills.Skill.ASSET, "已保存创作配方《" + saved.recipe().name() + "》。输入 @ 可选用此配方。", details);
        return new Outcome(saved, reply, false, true);
    }

    private Outcome generateAssetReferences(Context c, JsonNode args) {
        var selected = references.forRun(c.id());
        if (selected.stream().anyMatch(ref -> ref.kind() == AgentReferences.Kind.RECIPE))
            throw ApiException.badRequest("请按素材使用所选配方提交出图");
        var keys = selected.stream().map(AgentReferences.Reference::key).collect(java.util.stream.Collectors.toSet());
        var type = AssetType.valueOf(args.path("type").asText("ALL"));
        var results = imageTasks.submitMissingAssetImages(c.user(), c.project(), type, keys);
        long submitted = results.stream().filter(result -> result.state() == AssetSubmissionState.SUBMITTED).count();
        long attention = results.stream().filter(result -> result.state() == AssetSubmissionState.BLOCKED
            || result.state() == AssetSubmissionState.FAILED).count();
        long skipped = results.size() - submitted - attention;
        String message = results.isEmpty() ? "没有匹配的人物或场景素材"
            : "素材参考图：已提交 " + submitted + " 项，已跳过 " + skipped + " 项，需处理 " + attention + " 项。";
        var details = results.stream().map(result -> (result.type() == AssetType.CHARACTER ? "人物" : "场景")
            + "《" + result.name() + "》 · " + result.reason()).toList();
        var reply = AgentResult.note(WorkbenchSkills.Skill.ASSET, message, details);
        return new Outcome(Map.of("message", message, "members", results), reply, false, true);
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
            args.path("title").asText(), planShots, planShots ? shotCount : 0, creativeInstruction(c, args));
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
            var draft = creative.script(c.user(), c.episode(), c.project(), childKey(c, "SCRIPT"), creativeInstruction(c, args));
            return scriptProgress(c, draft, "正在整理剧本", "剧本草案已就绪，待审阅");
        }
        rejectScriptWriteOptOut(instruction);
        if (action.equals("WRITE")) {
            String brief = args.path("brief").asText().strip();
            var draft = creative.originalScript(c.user(), c.project(), c.episode(), c.id(), instruction,
                brief.isEmpty() ? instruction : brief);
            return scriptProgress(c, draft, "正在按设定创作剧本", "已保存原创剧本");
        }
        var revision = args.get("storyRevision");
        Long expectedRevision = revision == null ? null : revision.longValue();
        if (expectedRevision != null && expectedRevision < 0)
            throw ApiException.badRequest("正文版本不能为负数");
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

    private void rejectScriptWriteOptOut(String instruction) {
        if (instruction.matches("(?s).*(?:不要|不用|无需|先不|别|暂不)\\s*(?:直接)?\\s*(?:覆盖正文|保存|写入|落盘|操作工作台).*")
            || instruction.matches("(?s).*(?:先给(?:我)?(?:一份)?草案|只在聊天里|仅在聊天里|先在聊天里).*"))
            throw ApiException.badRequest("用户要求先在聊天中讨论或审阅，请不要写入分集");
    }

    private void requireSkill(Context c) {
        if (!db.fetchExists(db.selectOne().from("agent_tool_call").where(
            "run_id=? and name='load_skill' and result->>'ok'='true'", c.id())))
            throw ApiException.badRequest("请先加载适用于当前角色的 Skill");
    }

    private UUID childKey(Context c, String role) {
        return UUID.nameUUIDFromBytes((c.id() + ":delegate_child:" + role).getBytes(StandardCharsets.UTF_8));
    }

    private String creativeInstruction(Context c, JsonNode args) {
        String instruction = c.run().get("instruction", String.class);
        String brief = args.path("brief").asText().strip();
        return brief.isEmpty() ? instruction : instruction + "\n本会话已确认的创作要求：\n" + brief;
    }

    private Outcome scriptAndStoryboardDrafts(Context c, int count, String instruction) {
        var script = creative.script(c.user(), c.episode(), c.project(), childKey(c, "SCRIPT"), instruction);
        if (script.state() == CreativeWorkflows.CreativeState.QUEUED || script.state() == CreativeWorkflows.CreativeState.RUNNING)
            return new Outcome(null, AgentResult.note(WorkbenchSkills.Skill.STORY, "正在整理剧本草案", List.of()), true, false);
        if (script.state() != CreativeWorkflows.CreativeState.READY) throw ApiException.conflict("剧本草案未完成：" + script.error());
        var board = creative.storyboard(c.user(), c.episode(), c.project(), childKey(c, "STORYBOARD"), script.id(), instruction,
            count == 0 ? null : count);
        if (board.state() == CreativeWorkflows.CreativeState.QUEUED || board.state() == CreativeWorkflows.CreativeState.RUNNING)
            return new Outcome(null, AgentResult.note(WorkbenchSkills.Skill.SHOT, "剧本草案已就绪，正在规划分镜草案", List.of()), true, false);
        if (board.state() != CreativeWorkflows.CreativeState.READY) throw ApiException.conflict("分镜草案未完成：" + board.error());
        var reply = AgentResult.storyboard(c.project(), c.episode(), board.id(), "剧本与分镜草案已就绪，待审阅");
        return new Outcome(Map.of("scriptId", script.id(), "storyboardId", board.id(), "message", reply.message()), reply, false, true);
    }

    private int shotCount(JsonNode args) {
        int count = args.path("shotCount").asInt();
        if (count < 0 || count > 300) throw ApiException.badRequest("分镜数量须为 1 至 300，未指定时填 0");
        return count;
    }

    private Outcome executeAction(Context c, String instruction) {
        WorkbenchSkills.Command command = null;
        try { command = WorkbenchSkills.route(instruction); }
        catch (IllegalArgumentException ignored) { /* Workflow commands are handled by WorkbenchCommands. */ }
        if (command != null) {
            var action = command.action();
            if (action == WorkbenchSkills.Action.NEW_EPISODE) guardNewEpisode(c.run().get("instruction", String.class));
            if (action == WorkbenchSkills.Action.SAVE_STORY) rejectScriptWriteOptOut(c.run().get("instruction", String.class));
        }
        if (references.forRun(c.id()).stream().anyMatch(reference -> reference.kind() == AgentReferences.Kind.RECIPE)) {
            if (WorkbenchSkills.isStoryToImages(instruction))
                throw ApiException.badRequest("请先拆镜，再使用配方逐镜出图");
            if (command != null) {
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
            || instruction.matches("(?s).*(?:不要|不用|无需|别|先不)\\s*(?:改动任何内容|改任何内容|写入项目|保存任何内容).*");
    }

    private static boolean isWriteTool(String name, JsonNode args) {
        return switch (name) {
            case "execute_action" -> {
                String command = args.path("instruction").asText();
                if (WorkbenchSkills.isStoryToImages(command) || AgentIntentRouter.isContinue(command)) yield true;
                yield WorkbenchSkills.route(command).action().writes();
            }
            case "start_project_idea", "rename_episode", "create_empty_episode", "episode_script", "continue_episode", "delegate_child", "generate_image", "generate_asset_references", "evaluate_image",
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

    static boolean confirmsPlanWithoutId(String instruction) {
        return instruction.strip().matches("(?:请\\s*)?确认(?:分集草案|分集与素材)[。！？!?]*");
    }

    private void guardNewEpisode(String original) {
        if (explicitlyKeepsCurrentEpisode(original)) throw ApiException.badRequest("用户要求保留当前分集");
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
