package com.vibestory.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.vibestory.agent.AgentLoopModel;
import com.vibestory.agent.AgentRuntime;
import com.vibestory.agent.CreativeWorker;
import com.vibestory.auth.Viewer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"vibestory.worker.enabled=false", "vibestory.mock-only=true"})
@AutoConfigureMockMvc
class AgentRuntimeIntegrationTest extends PostgresSupport {
    @Autowired DSLContext db;
    @Autowired ObjectMapper json;
    @Autowired MockMvc mvc;
    @Autowired CreativeWorker worker;
    @Autowired AgentRuntime runtime;
    @MockitoSpyBean AgentLoopModel model;
    Viewer alice;
    Viewer bob;
    long project;
    long episode;
    UUID conversation;
    String creative;
    final String source = "独立上下文标记。沈夜推开便利店的门，店员递来一张旧纸条，提醒他不要前往长街尽头。";

    @BeforeEach void setup() throws Exception {
        resetDatabase(db);
        alice = viewer("loop@agent.test");
        bob = viewer("other@agent.test");
        project = db.fetchOne("insert into project(user_id,name,visual_type) values (?,'工具循环','realistic') returning id", alice.id()).get(0, Long.class);
        episode = db.fetchOne("insert into episode(user_id,project_id,title,episode_index,story_content) values (?,?,'雨夜',1,?) returning id",
            alice.id(), project, source).get(0, Long.class);
        creative = "/api/episodes/" + episode + "/creative";
        conversation = UUID.fromString(postJson(creative + "/session", null).path("mainSessionId").asText());
    }

    @Test void mainLoadsSkillsAndExecutesDirectToolsWithDurableReceipts() throws Exception {
        UUID key = UUID.randomUUID();
        var message = chat("确认全部镜头", key).path("messages").get(0);
        UUID run = UUID.fromString(message.path("execution").path("id").asText());
        assertThat(message.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(toolNames(run)).containsExactly("load_skill","get_status","load_skill","execute_action");
        assertThat(chat("确认全部镜头", key).path("messages")).hasSize(1);
        assertThat(db.fetchCount(db.selectFrom("agent_run"))).isEqualTo(1);
        assertThat(db.fetchCount(db.selectFrom("agent_model_call"))).isGreaterThan(1);
        assertThat(db.fetchOne("select request from agent_model_call where run_id=? order by round desc limit 1", run).get(0, String.class))
            .contains("tool_call_id", "确认全部镜头").doesNotContain(source);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/agent/runs/" + run).with(user(bob))).andExpect(status().isNotFound());
    }

    @Test void assetMentionsPersistAsScopedContextAndParticipateInReplay() throws Exception {
        String character = db.fetchOne("""
            insert into character_asset(user_id,project_id,name,description)
            values (?,?,'阿枝','末班电车的检票员') returning id
            """, alice.id(), project).get(0, String.class);
        long otherProject = db.fetchOne("""
            insert into project(user_id,name,visual_type) values (?,'另一个项目','realistic') returning id
            """, alice.id()).get(0, Long.class);
        String foreignScene = db.fetchOne("""
            insert into scene_asset(user_id,project_id,name) values (?,?,'别处') returning id
            """, alice.id(), otherProject).get(0, String.class);
        UUID key = UUID.randomUUID();
        String path = "/api/agent/conversations/" + conversation + "/messages";
        java.util.function.Function<String, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder> request =
            reference -> multipart(path).param("requestKey", key.toString()).param("episodeId", Long.toString(episode))
                .param("instruction", "介绍引用的人物").param("referenceKeys", reference).with(user(alice)).with(csrf());
        mvc.perform(request.apply("SCENE:" + foreignScene)).andExpect(status().isNotFound());
        assertThat(db.fetchCount(db.selectFrom("agent_run"))).isZero();

        var sent = json.readTree(mvc.perform(request.apply("CHARACTER:" + character)).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString()).path("messages").get(0);
        assertThat(sent.path("instruction").asText()).isEqualTo("介绍引用的人物");
        assertThat(sent.path("references").get(0).path("name").asText()).isEqualTo("阿枝");
        assertThat(db.fetchOne("select request from agent_model_call order by round limit 1").get(0, String.class))
            .contains("本轮引用", "阿枝", "末班电车的检票员");
        mvc.perform(request.apply("CHARACTER:" + character)).andExpect(status().isOk());
        mvc.perform(request.apply("SCENE:" + foreignScene)).andExpect(status().isConflict());
        assertThat(db.fetchCount(db.selectFrom("agent_chat_message"))).isEqualTo(1);
    }

    @Test void projectChatSubmitsMissingAssetReferencesAndReportsPartialResults() throws Exception {
        db.execute("insert into character_asset(user_id,project_id,name,description) values (?,?,'林越','夜班检票员')", alice.id(), project);
        long illustrated = db.fetchOne("insert into character_asset(user_id,project_id,name) values (?,?,'老周') returning id",
            alice.id(), project).get(0, Long.class);
        db.execute("""
            insert into asset_version(user_id,project_id,character_id,source,label,storage_key,media_type,is_selected)
            values (?,?,?,'uploaded','基准图','fixture-reference.png','image/png',true)
            """, alice.id(), project, illustrated);
        long active = db.fetchOne("insert into scene_asset(user_id,project_id,name) values (?,?,'楼道') returning id",
            alice.id(), project).get(0, Long.class);
        long unknown = db.fetchOne("insert into scene_asset(user_id,project_id,name) values (?,?,'水箱间') returning id",
            alice.id(), project).get(0, Long.class);
        for (long asset : List.of(active, unknown)) {
            mvc.perform(post("/api/assets/scenes/" + asset + "/image-tasks").with(user(alice)).with(csrf())
                .contentType("application/json").content("{}")).andExpect(status().isAccepted());
        }
        db.execute("update task set status='UNKNOWN' where type='ASSET_IMAGE' and target_type='SCENE' and target_id=?", unknown);
        db.execute("insert into scene_asset(user_id,project_id,name,description) values (?,?,'坏输入',?)", alice.id(), project, "字".repeat(9000));
        db.execute("insert into scene_asset(user_id,project_id,name,description) values (?,?,'顶楼天台','夜空和护栏')", alice.id(), project);
        long otherProject = db.fetchOne("insert into project(user_id,name,visual_type) values (?,'另一个项目','realistic') returning id",
            alice.id()).get(0, Long.class);
        db.execute("insert into scene_asset(user_id,project_id,name) values (?,?,'不在本项目')", alice.id(), otherProject);

        String instruction = "你把这些人物跟场景素材都生成一下";
        UUID session = UUID.randomUUID();
        var first = projectChat(project, session, instruction).path("messages").get(0);
        assertThat(first.path("execution").path("state").asText()).isEqualTo("DONE");
        UUID run = UUID.fromString(first.path("execution").path("id").asText());
        assertThat(toolNames(run)).containsExactly("load_skill", "get_status", "generate_asset_references");
        assertThat(first.path("result").path("message").asText()).contains("已提交 2 项", "已跳过 2 项", "需处理 2 项");
        assertThat(first.path("result").path("details").toString()).contains("林越", "顶楼天台", "已有参考图", "已有生成任务", "原生成结果未知", "坏输入");
        var tasks = db.fetch("select project_id,status,input_snapshot from task where type='ASSET_IMAGE' order by id");
        assertThat(tasks).hasSize(4).allSatisfy(task -> assertThat(task.get("project_id", Long.class)).isEqualTo(project));
        assertThat(tasks.get(2).get("input_snapshot", String.class)).contains("林越", "夜班检票员");
        assertThat(tasks.get(3).get("input_snapshot", String.class)).contains("顶楼天台", "夜空和护栏");

        var again = projectChat(project, session, instruction).path("messages").get(1);
        assertThat(again.path("result").path("message").asText()).contains("已提交 0 项");
        assertThat(db.fetchCount(db.selectFrom("task"))).isEqualTo(4);
    }

    @Test void assetBatchUsesOnlyExplicitlyMentionedAssetsWhenPresent() throws Exception {
        long character = db.fetchOne("insert into character_asset(user_id,project_id,name) values (?,?,'林越') returning id",
            alice.id(), project).get(0, Long.class);
        long scene = db.fetchOne("insert into scene_asset(user_id,project_id,name) values (?,?,'楼道') returning id",
            alice.id(), project).get(0, Long.class);
        db.execute("insert into scene_asset(user_id,project_id,name) values (?,?,'顶楼天台')", alice.id(), project);
        var response = mvc.perform(multipart("/api/agent/conversations/" + conversation + "/messages")
            .param("requestKey", UUID.randomUUID().toString()).param("episodeId", Long.toString(episode))
            .param("instruction", "把选中的人物和场景都生成参考图")
            .param("referenceKeys", "CHARACTER:" + character, "SCENE:" + scene).with(user(alice)).with(csrf()))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        var message = json.readTree(response).path("messages").get(0);
        assertThat(message.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(db.fetch("select target_type || ':' || target_id from task order by id").getValues(0, String.class))
            .containsExactly("CHARACTER:" + character, "SCENE:" + scene);
    }

    @Test void streamsToolProgressBeforeReplyAndPreservesMarkdownWithTheReceipt() throws Exception {
        String markdown = "**可以继续创作**\n\n1. 检查本集镜头\n2. 选择下一步";
        doAnswer(call -> {
            var reply = (AgentLoopModel.Reply) call.callRealMethod();
            if (reply.message().has("tool_calls")) return reply;
            return new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant").put("content", markdown), reply.usage());
        }).when(model).complete(anyString(), any());
        String path = "/api/agent/conversations/" + conversation;
        String body = mvc.perform(multipart(path + "/messages/stream")
            .param("requestKey", UUID.randomUUID().toString()).param("projectId", Long.toString(project))
            .param("episodeId", Long.toString(episode)).param("instruction", "确认全部镜头")
            .with(user(alice)).with(csrf())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        var events = new java.util.ArrayList<JsonNode>();
        for (String line : body.lines().toList()) events.add(json.readTree(line));
        assertThat(events.getFirst().path("type").asText()).isEqualTo("start");
        assertThat(events.getLast().path("type").asText()).isEqualTo("complete");
        int firstDelta = java.util.stream.IntStream.range(0, events.size())
            .filter(i -> events.get(i).path("type").asText().equals("delta")).findFirst().orElseThrow();
        var progress = events.subList(1, firstDelta);
        assertThat(progress).anySatisfy(event -> {
            assertThat(event.path("type").asText()).isEqualTo("progress");
            assertThat(event.path("activeTool").asText()).isEqualTo("execute_action");
        }).anySatisfy(event -> {
            assertThat(event.path("execution").path("trace").path(3).path("tool").asText()).isEqualTo("execute_action");
        });
        assertThat(events.stream().filter(event -> event.path("type").asText().equals("delta"))
            .map(event -> event.path("text").asText()).collect(java.util.stream.Collectors.joining())).isEqualTo(markdown);
        var saved = getJson(path).path("messages").get(0).path("result");
        assertThat(saved.path("message").asText()).isNotBlank();
        assertThat(saved.path("replyText").asText()).isEqualTo(markdown);
        assertThat(events.getLast().path("transcript").path("messages").get(0).path("result")).isEqualTo(saved);
    }

    @Test void aShortDramaRequestCreatesOneProjectAndOnePlanAcrossMessageReplay() throws Exception {
        UUID chatId = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        String instruction = "帮我做个雨夜悬疑主题的短剧";
        String path = "/api/agent/conversations/" + chatId + "/messages";
        var first = json.readTree(mvc.perform(multipart(path).param("requestKey", key.toString())
            .param("instruction", instruction).with(user(alice)).with(csrf()))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        var result = first.path("messages").get(0).path("result");
        String projectId = result.path("projectId").asText();
        String planId = result.path("projectPlanId").asText();
        String projectPath = "/api/projects/" + projectId;
        String creativePath = projectPath + "/creative";
        assertThat(getJson(projectPath).path("name").asText()).isEqualTo("雨夜悬疑");
        var pending = getJson(creativePath);
        assertThat(pending.path("source").path("kind").asText()).isEqualTo("IDEA");
        assertThat(pending.path("source").path("ideaText").asText()).isEqualTo(instruction);
        assertThat(pending.path("plan").path("state").asText()).isEqualTo("QUEUED");
        assertThat(pending.path("plan").path("id").asText()).isEqualTo(planId);

        var replay = json.readTree(mvc.perform(multipart(path).param("requestKey", key.toString())
            .param("instruction", instruction).with(user(alice)).with(csrf()))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(replay.path("messages")).hasSize(1);
        assertThat(replay.path("messages").get(0).path("result")).isEqualTo(result);
        assertThat(db.fetchCount(db.selectFrom("project").where("name='雨夜悬疑'"))).isEqualTo(1);
        assertThat(db.fetchCount(db.selectFrom("creative_source").where("project_id=?", Long.parseLong(projectId)))).isEqualTo(1);
        assertThat(db.fetchCount(db.selectFrom("creative_turn"))).isEqualTo(1);
        mvc.perform(get(creativePath).with(user(bob))).andExpect(status().isNotFound());

        worker.runOne();
        assertThat(getJson(creativePath).path("plan").path("state").asText()).isEqualTo("READY");
        assertThat(getJson(creativePath + "/plan/" + planId).path("episodes")).isNotEmpty();
        assertThat(getJson(projectPath).path("episodes")).isEmpty();
    }

    @Test void confirmedConversationIdeaCanStartAProjectAndItsPlanCanBeAcceptedWithoutRepeatingAnId() throws Exception {
        long emptyProject = db.fetchOne("insert into project(user_id,name,visual_type) values (?,'新故事','realistic') returning id",
            alice.id()).get(0, Long.class);
        UUID session = UUID.randomUUID();
        String idea = "夜班检票员发现一张明天的车票，乘客却坚持说列车昨天已经到站。";
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            if (!call.getArgument(0).equals("MAIN")) return call.callRealMethod();
            return switch (turns.getAndIncrement()) {
                case 0 -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                    .put("content", "建议设定：" + idea + "同意后我会保存到项目并规划分集。"), json.createObjectNode());
                case 1 -> reply("start_project_idea", Map.of("idea", idea, "output", "SCRIPT_AND_SHOTS", "shotsPerEpisode", 5));
                case 2 -> reply("execute_action", Map.of("instruction", "确认分集草案"));
                default -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                    .put("content", "已采用这版分集安排。"), json.createObjectNode());
            };
        }).when(model).complete(anyString(), any());
        projectChat(emptyProject, session, "先给这个短剧想一个设定，确定后每集拆五个分镜");
        var planned = projectChat(emptyProject, session, "就这个，开工吧").path("messages").get(1);
        assertThat(planned.path("execution").path("state").asText()).isEqualTo("DONE");
        String planId = planned.path("result").path("projectPlanId").asText();
        assertThat(getJson("/api/projects/" + emptyProject + "/creative").path("source").path("ideaText").asText()).isEqualTo(idea);
        assertThat(getJson("/api/projects/" + emptyProject + "/creative").path("plan").path("shotsPerEpisode").asInt()).isEqualTo(5);
        worker.runOne();
        assertThat(getJson("/api/projects/" + emptyProject + "/creative").path("plan").path("state").asText()).isEqualTo("READY");
        var accepted = projectChat(emptyProject, session, "看过了，就用这一版分集安排").path("messages").get(2);
        assertThat(accepted.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(db.fetchOne("select state from creative_turn where id=?", UUID.fromString(planId)).get(0, String.class)).isEqualTo("APPLIED");
        assertThat(getJson("/api/projects/" + emptyProject).path("episodes")).isNotEmpty();
        assertThat(db.fetchOne("select input_snapshot->>'requestedShotCount' from task where project_id=?", emptyProject)
            .get(0, String.class)).isEqualTo("5");
    }

    @Test void mainWaitsForIndependentScriptAndStoryboardAndContinuesAfterReload() throws Exception {
        UUID key = UUID.randomUUID();
        var first = chat("先整理本集剧本，然后规划分镜", key).path("messages").get(0);
        UUID run = UUID.fromString(first.path("execution").path("id").asText());
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("WAITING");
        worker.runOne();
        runtime.resumeOne();
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("WAITING");
        worker.runOne();
        runtime.resumeOne();
        var transcript = getJson("/api/agent/conversations/" + conversation);
        assertThat(transcript.path("messages").get(0).path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(transcript.path("messages").get(0).path("result").path("message").asText()).contains("剧本与分镜草案已就绪");
        var children = db.fetch("select * from agent_run where role <> 'MAIN' order by created_at");
        assertThat(children).hasSize(2);
        assertThat(children.get(0).get("session_id")).isNotEqualTo(children.get(1).get("session_id")).isNotEqualTo(conversation);
        assertThat(toolNames(children.get(0).get("id", UUID.class))).containsExactly("load_skill","read_input","read_previous","submit_draft");
        assertThat(toolNames(children.get(1).get("id", UUID.class))).containsExactly("load_skill","read_input","read_previous","submit_draft");
        var mainRequests = db.fetch("select request from agent_model_call where run_id=?", run).getValues(0, String.class);
        assertThat(String.join("", mainRequests)).doesNotContain("独立上下文标记").contains("await_child", "summary");
        assertThat(db.fetchCount(db.selectFrom("shot"))).isZero(); // Never adopt or generate media without the user.
        assertThat(chat("先整理本集剧本，然后规划分镜", key).path("messages")).hasSize(1);
        assertThat(db.fetchCount(db.selectFrom("creative_turn"))).isEqualTo(2);
    }

    @Test void tooManyShotsRevisesSavedStoryboardUsingTheOriginalProjectCountWithoutRewritingTheStory() throws Exception {
        String idea = source + "做成三集，每集5个分镜。";
        long sourceId = db.fetchOne("insert into creative_source(project_id,request_key,name,body,kind) values (?,?,'想法',?,'IDEA') returning id",
            project, UUID.randomUUID(), idea).get(0, Long.class);
        UUID planSession = UUID.randomUUID(), planId = UUID.randomUUID();
        db.execute("insert into creative_session(id,project_id,role) values (?,?,'PLAN')", planSession, project);
        // A pre-V37 plan only retained the count in the frozen idea, like the reported project.
        db.execute("""
            insert into creative_turn(id,session_id,request_key,source_id,instruction,provider,endpoint,model,state)
            values (?,?,?,?,'','mock','','mock','APPLIED')
            """, planId, planSession, UUID.randomUUID(), sourceId);
        db.execute("insert into creative_episode_source values (?,?,?,?,?)", episode, sourceId, planId, 0, idea.length());
        for (int i = 1; i <= 17; i++) db.execute("""
            insert into shot(user_id,project_id,episode_id,seq,scene_name,description)
            values (?,?,?,?,'便利店',?)
            """, alice.id(), project, episode, i, "已有镜头 " + i + " 的现场细节");

        UUID key = UUID.randomUUID();
        var first = chat("17个镜头有点太多了", key).path("messages").get(0);
        UUID run = UUID.fromString(first.path("execution").path("id").asText());
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("WAITING");
        worker.runOne(); runtime.resumeOne();
        var message = getJson("/api/agent/conversations/" + conversation).path("messages").get(0);
        assertThat(message.path("execution").path("state").asText()).isEqualTo("DONE");
        String boardId = message.path("result").path("storyboardId").asText();
        assertThat(boardId).isNotBlank();
        assertThat(toolNames(run)).contains("delegate_child", "await_child").doesNotContain("episode_script");
        assertThat(db.fetchCount(db.selectFrom("creative_turn").where("session_id in (select id from creative_session where role='SCRIPT')"))).isZero();
        var input = json.readTree(db.fetchOne("select result from agent_tool_call where run_id=? and name='read_input'", UUID.fromString(boardId)).get(0, String.class)).path("data");
        assertThat(input.path("script").asText()).isEqualTo(source);
        assertThat(input.path("currentShots")).hasSize(17);
        assertThat(input.path("requestedShotCount").asInt()).isEqualTo(5);
        var preview = getJson(creative + "/storyboard/" + boardId);
        assertThat(preview.path("shots")).hasSize(5);
        assertThat(preview.path("originalShotCount").asInt()).isEqualTo(17);
        assertThat(getJson("/api/episodes/" + episode + "/shots")).hasSize(17);
        assertThat(chat("17个镜头有点太多了", key).path("messages")).hasSize(1);

        var applied = postJson(creative + "/storyboard/" + boardId + "/apply", null);
        assertThat(applied.path("appliedIds")).hasSize(5);
        assertThat(postJson(creative + "/storyboard/" + boardId + "/apply", null)).isEqualTo(applied);
        assertThat(getJson("/api/episodes/" + episode + "/shots")).hasSize(5);
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(source);
        assertThat(db.fetchCount(db.selectFrom("task"))).isZero();
    }

    @Test void storyboardReplacementRejectsChangedShotsAndMediaAndAcceptsReviewedMedia() throws Exception {
        long shot = db.fetchOne("insert into shot(user_id,project_id,episode_id,seq,scene_name,description) values (?,?,?,1,'便利店','原画面') returning id",
            alice.id(), project, episode).get(0, Long.class);
        String board = postJson(creative + "/storyboard", Map.of("requestKey", UUID.randomUUID(), "shotCount", 2)).path("id").asText();
        worker.runOne();
        db.execute("insert into shot_image(shot_id,episode_id,storage_key) values (?,?,'mock-frame')", shot, episode);
        mvc.perform(post(creative + "/storyboard/" + board + "/apply").with(user(alice)).with(csrf())).andExpect(status().isConflict());
        assertThat(db.fetchCount(db.selectFrom("shot_image"))).isEqualTo(1);
        board = postJson(creative + "/storyboard", Map.of("requestKey", UUID.randomUUID(), "shotCount", 2)).path("id").asText();
        worker.runOne();
        assertThat(getJson(creative + "/storyboard/" + board).path("replacesMedia").asBoolean()).isTrue();
        db.execute("update episode set shot_revision=shot_revision+1 where id=?", episode);
        mvc.perform(post(creative + "/storyboard/" + board + "/apply").with(user(alice)).with(csrf())).andExpect(status().isConflict());
        board = postJson(creative + "/storyboard", Map.of("requestKey", UUID.randomUUID(), "shotCount", 2)).path("id").asText();
        worker.runOne();
        mvc.perform(post(creative + "/storyboard/" + board + "/apply").with(user(bob)).with(csrf())).andExpect(status().isNotFound());
        postJson(creative + "/storyboard/" + board + "/apply", null);
        assertThat(getJson("/api/episodes/" + episode + "/shots")).hasSize(2);
        assertThat(db.fetchCount(db.selectFrom("shot_image"))).isZero();
    }

    @Test void episodeRequestFillsAnExistingBlankEpisodeAndRejectsOverwritingIt() throws Exception {
        long sequel = db.fetchOne("""
            insert into episode(user_id,project_id,title,episode_index) values (?,?,'追踪',2) returning id
            """, alice.id(), project).get(0, Long.class);
        String path = "/api/agent/conversations/" + UUID.randomUUID() + "/messages";
        String instruction = "接着上一集续写本集，再拆成 5 个分镜";
        var first = json.readTree(mvc.perform(multipart(path).param("requestKey", UUID.randomUUID().toString())
            .param("projectId", Long.toString(project)).param("episodeId", Long.toString(sequel))
            .param("instruction", instruction).with(user(alice)).with(csrf()))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(first.path("messages").get(0).path("execution").path("state").asText()).isEqualTo("WAITING");
        worker.runOne();
        runtime.resumeOne();
        worker.runOne();
        runtime.resumeOne();
        assertThat(getJson("/api/episodes/" + sequel + "/shots")).hasSize(5);
        var story = getJson("/api/episodes/" + sequel).path("story").asText();
        assertThat(story).contains("次日清晨");

        var repeated = json.readTree(mvc.perform(multipart(path).param("requestKey", UUID.randomUUID().toString())
            .param("projectId", Long.toString(project)).param("episodeId", Long.toString(sequel))
            .param("instruction", instruction).with(user(alice)).with(csrf()))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(repeated.path("messages").get(1).path("error").asText()).contains("已有正文或镜头");
        assertThat(getJson("/api/episodes/" + sequel).path("story").asText()).isEqualTo(story);
        assertThat(db.fetchCount(db.selectFrom("episode"))).isEqualTo(2);
    }

    @Test void projectRequestAppendsOneEpisodeWithNewStoryAndFiveShotsAcrossWorkerResumes() throws Exception {
        UUID chatId = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        String path = "/api/agent/conversations/" + chatId;
        String instruction = "能帮我新建一集吗，剧情你自己扩展一下，新的这集大概5个分镜就行";
        var request = multipart(path + "/messages/stream").param("requestKey", key.toString())
            .param("projectId", Long.toString(project)).param("instruction", instruction).with(user(alice)).with(csrf());
        String stream = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(stream).contains("\"type\":\"start\"", "\"type\":\"complete\"");
        var first = getJson(path).path("messages").get(0);
        UUID run = UUID.fromString(first.path("execution").path("id").asText());
        long sequel = first.path("result").path("episodeId").asLong();
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("WAITING");
        assertThat(sequel).isNotEqualTo(episode).isPositive();

        worker.runOne();
        runtime.resumeOne();
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("WAITING");
        assertThat(getJson("/api/episodes/" + sequel).path("story").asText()).contains("次日清晨").isNotEqualTo(source);

        worker.runOne();
        runtime.resumeOne();
        var finished = getJson(path).path("messages").get(0);
        assertThat(finished.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(finished.path("result").path("message").asText()).contains("5 个分镜");
        assertThat(getJson("/api/episodes/" + sequel + "/shots")).hasSize(5);
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(source);
        assertThat(db.fetchOne("select continuation_source_episode_id from creative_turn where request_key=? and body is not null",
            run).get(0, Long.class)).isEqualTo(episode);
        assertThat(db.fetchCount(db.selectFrom("task"))).isZero();

        mvc.perform(request).andExpect(status().isOk());
        runtime.drive(run);
        assertThat(getJson(path).path("messages")).hasSize(1);
        assertThat(db.fetchCount(db.selectFrom("episode"))).isEqualTo(2);
        assertThat(db.fetchCount(db.selectFrom("creative_turn"))).isEqualTo(2);
    }

    @Test void aSingleDraftCallWaitsForBothArtifactsAndKeepsFiveShotsUnapplied() throws Exception {
        doAnswer(call -> call.getArgument(0).equals("MAIN")
            ? reply("delegate_child", Map.of("role", "SCRIPT_AND_STORYBOARD", "instruction", "整理并拆镜，结尾保留闪两下的暗号", "shotCount", 5))
            : call.callRealMethod()).when(model).complete(anyString(), any());
        var submitted = chat("把这集理顺，再给我五个可拍的画面草案。", UUID.randomUUID()).path("messages").get(0);
        UUID run = UUID.fromString(submitted.path("execution").path("id").asText());
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("WAITING");
        worker.runOne();
        runtime.resumeOne();
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("WAITING");
        worker.runOne();
        runtime.resumeOne();
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("DONE");
        assertThat(toolNames(run)).containsExactly("delegate_child");
        var drafts = getJson(creative);
        assertThat(drafts.path("script").path("state").asText()).isEqualTo("READY");
        assertThat(drafts.path("storyboard").path("summary").asText()).contains("5 镜");
        assertThat(drafts.path("storyboard").path("state").asText()).isEqualTo("READY");
        assertThat(db.fetch("select instruction from creative_turn").getValues(0, String.class))
            .hasSize(2).allMatch(instruction -> instruction.contains("结尾保留闪两下的暗号"));
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(source);
        assertThat(db.fetchCount(db.selectFrom("shot"))).isZero();
    }

    @Test void writesAnOriginalScriptIntoTheBlankFirstEpisodeWithoutCreatingShots() throws Exception {
        db.execute("update episode set story_content='' where id=?", episode);
        var message = chat("写这个空白第一集的开场。设定是电车检票员找到一张明天的车票。写两场可拍的正文，直接保存到当前集。只写正文，先别拆镜。",
            UUID.randomUUID()).path("messages").get(0);
        UUID run = UUID.fromString(message.path("execution").path("id").asText());
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("WAITING");
        worker.runOne();
        runtime.resumeOne();
        assertThat(runtime.view(alice.id(), run).state()).isEqualTo("DONE");
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).contains("【第一场】", "【第二场】");
        assertThat(db.fetchCount(db.selectFrom("episode"))).isEqualTo(1);
        assertThat(db.fetchCount(db.selectFrom("shot"))).isZero();
    }

    @Test void savesOnlyTheCompleteScreenplayFromAnEarlierModelReply() throws Exception {
        db.execute("update episode set story_content='' where id=?", episode);
        String script = "【第一场】检票员举起明天的车票。\n" + "她隔着玻璃望着漆黑的站台。\n".repeat(180) + "广播响起。";
        String chatReply = "以下是剧本。\n\n<!-- screenplay -->\n\n" + script
            + "\n\n<!-- /screenplay -->\n\n要不要我存进第一集？";
        doAnswer(call -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant").put("content", chatReply),
            json.createObjectNode())).when(model).complete(anyString(), any());
        var draft = chat("先在聊天里写个末班车的开场。", UUID.randomUUID()).path("messages").get(0);
        UUID sourceRun = UUID.fromString(draft.path("execution").path("id").asText());
        assertThat(draft.path("result").path("message").asText()).hasSizeLessThan(script.length());
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEmpty();
        doAnswer(call -> reply("episode_script", Map.of("action", "SAVE_REPLY", "replyRunId", sourceRun.toString())))
            .when(model).complete(anyString(), any());
        UUID key = UUID.randomUUID();
        String save = "可以，就按刚才说的办。";
        var saved = chat(save, key).path("messages").get(1);
        assertThat(saved.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(script);
        UUID savedRun = UUID.fromString(saved.path("execution").path("id").asText());
        assertThat(db.fetchOne("select result->'data'->>'sourceId' from agent_tool_call where run_id=?", savedRun)
            .get(0, String.class)).isEqualTo(sourceRun.toString());
        assertThat(chat(save, key).path("messages")).hasSize(2);
        assertThat(getJson("/api/episodes/" + episode).path("storyRevision").asInt()).isEqualTo(1);
    }

    @Test void savesLegacySceneHeadingsAndEndingWithoutTheChatAroundThem() throws Exception {
        db.execute("update episode set story_content='' where id=?", episode);
        String script = "第二集\n\n第一场 内·车库·夜\n阿枝看着停止转动的钟。\n\n"
            + "第二场 内·车厢·夜\n广播报出一个不存在的站名。\n\n（第二集·两场完）";
        String chatReply = "好的，下面是两场开场。\n\n" + script
            + "\n\n以上只是这一集的正文草稿，没有保存。你可以告诉我要不要存进第二集。";
        doAnswer(call -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant").put("content", chatReply),
            json.createObjectNode())).when(model).complete(anyString(), any());
        chat("先在聊天里试写第二集。", UUID.randomUUID());
        doAnswer(call -> reply("episode_script", Map.of("action", "SAVE_REPLY", "text", chatReply)))
            .when(model).complete(anyString(), any());
        var saved = chat("把你刚写的那版存下来", UUID.randomUUID()).path("messages").get(1);
        assertThat(saved.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(script);
    }

    @Test void agentImageWithoutARecipeIgnoresUnboundSlotsAndSubmitsOnce() throws Exception {
        long scene = db.fetchOne("insert into scene_asset(user_id,project_id,name) values (?,?,'老电车车厢') returning id",
            alice.id(), project).get(0, Long.class);
        var round = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> switch (round.getAndIncrement()) {
            case 0 -> reply("get_image_context", Map.of("targetType", "SCENE", "target", "老电车车厢"));
            case 1 -> reply("generate_image", Map.of("targetType", "SCENE", "targetId", Long.toString(scene),
                "instruction", "空车厢，冷白顶灯，窗外是夜色", "recipeVersionId", "", "parameters", Map.of("lighting", "错误槽位")));
            default -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant").put("content", "已提交参考图"),
                json.createObjectNode());
        }).when(model).complete(anyString(), any());
        var result = chat("给老电车车厢生成一张参考图，空车厢，冷白顶灯，窗外夜色。", UUID.randomUUID()).path("messages").get(0);
        assertThat(result.path("execution").path("state").asText()).isEqualTo("DONE");
        var trace = result.path("execution").path("trace");
        assertThat(trace).hasSize(2);
        assertThat(trace).allMatch(step -> step.path("ok").asBoolean());
        assertThat(db.fetchCount(db.selectFrom("image_creation"))).isEqualTo(1);
        assertThat(db.fetchOne("select input_snapshot from task where type='ASSET_IMAGE'").get(0, String.class))
            .contains("冷白顶灯", "窗外是夜色").doesNotContain("错误槽位");
    }

    @Test void knownImageTargetCanGenerateWithoutRepeatingContextReadsOrKeywords() throws Exception {
        long scene = db.fetchOne("insert into scene_asset(user_id,project_id,name) values (?,?,'老电车车厢') returning id",
            alice.id(), project).get(0, Long.class);
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> turns.getAndIncrement() < 2
            ? reply("generate_image", Map.of("targetType", "SCENE", "targetId", Long.toString(scene), "instruction", "按已定构图，冷白顶灯与窗外夜色"))
            : new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "已提交车厢参考图。"), json.createObjectNode()))
            .when(model).complete(anyString(), any());
        var execution = chat("就照刚才的构图来一张", UUID.randomUUID()).path("messages").get(0).path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("DONE");
        assertThat(execution.path("trace")).hasSize(2).allMatch(step -> step.path("ok").asBoolean());
        assertThat(db.fetchCount(db.selectFrom("image_creation"))).isEqualTo(1);
        assertThat(db.fetchCount(db.selectFrom("task").where("type='ASSET_IMAGE'"))).isEqualTo(1);
    }

    @Test void relaxedImageToolsStillRejectTargetsFromAnotherProject() throws Exception {
        long foreign = db.fetchOne("insert into project(user_id,name,visual_type) values (?,'别处','realistic') returning id",
            alice.id()).get(0, Long.class);
        long scene = db.fetchOne("insert into scene_asset(user_id,project_id,name) values (?,?,'车厢') returning id",
            alice.id(), foreign).get(0, Long.class);
        var once = new AtomicBoolean();
        doAnswer(call -> once.compareAndSet(false, true)
            ? reply("generate_image", Map.of("targetType", "SCENE", "targetId", Long.toString(scene), "instruction", "冷白灯光"))
            : new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "当前项目内找不到该场景。"), json.createObjectNode()))
            .when(model).complete(anyString(), any());
        var execution = chat("就照刚才的构图来一张", UUID.randomUUID()).path("messages").get(0).path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("FAILED");
        assertThat(execution.path("trace").get(0).path("ok").asBoolean()).isFalse();
        assertThat(db.fetchCount(db.selectFrom("task"))).isZero();
    }

    @Test void conversationalApprovalCanReplaceStoryButStillRequiresTheCurrentRevision() throws Exception {
        String script = "【第一场】末班车停在空荡的站台，检票员举起一张来自明天的车票。";
        doAnswer(call -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
            .put("content", "<!-- screenplay -->\n" + script + "\n<!-- /screenplay -->\n可以用这一版替换本集正文。"), json.createObjectNode()))
            .when(model).complete(anyString(), any());
        chat("给本集试写一版新开场，先在聊天里", UUID.randomUUID());
        long revision = getJson("/api/episodes/" + episode).path("storyRevision").asLong();
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> switch (turns.getAndIncrement()) {
            case 0 -> reply("episode_script", Map.of("action", "SAVE_REPLY", "storyRevision", revision + 1));
            default -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "正文版本不一致，需要核对。"), json.createObjectNode());
        }).when(model).complete(anyString(), any());
        var failed = chat("好，这一版作为最终稿", UUID.randomUUID()).path("messages").get(1);
        assertThat(failed.path("execution").path("state").asText()).isEqualTo("FAILED");
        assertThat(failed.path("error").asText()).contains("正文已被修改");
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(source);
        doAnswer(call -> reply("episode_script", Map.of("action", "SAVE_REPLY", "storyRevision", revision)))
            .when(model).complete(anyString(), any());
        var saved = chat("核对过了，就按那一版办", UUID.randomUUID()).path("messages").get(2);
        assertThat(saved.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(script);
    }

    @Test void workbenchCommandsAcceptConversationalApprovalWithoutLoadingASkill() throws Exception {
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> switch (turns.getAndIncrement()) {
            case 0 -> reply("execute_action", Map.of("instruction", "确认全部镜头"));
            case 1 -> reply("execute_action", Map.of("instruction", "只重试上次失败的"));
            default -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "已核对本集镜头与失败任务。"), json.createObjectNode());
        }).when(model).complete(anyString(), any());
        var execution = chat("画面都定了，没成功的再跑一次", UUID.randomUUID()).path("messages").get(0).path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("FAILED");
        assertThat(execution.path("trace")).hasSize(2);
        assertThat(execution.path("trace").get(0).path("ok").asBoolean()).isTrue();
        assertThat(execution.path("trace").get(1).path("message").asText()).isEqualTo("本集还没有生成批次");
    }

    @Test void knownWorkbenchInstructionCanBeNormalizedWithoutVerbatimMatching() throws Exception {
        var once = new AtomicBoolean();
        doAnswer(call -> once.compareAndSet(false, true)
            ? reply("execute_action", Map.of("instruction", "请把项目风格设为写实"))
            : new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "已设置项目风格。"), json.createObjectNode()))
            .when(model).complete(anyString(), any());
        var execution = chat("把项目风格改为写实", UUID.randomUUID()).path("messages").get(0).path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("DONE");
        assertThat(execution.path("trace")).hasSize(1).allMatch(step -> step.path("ok").asBoolean());
    }

    @Test void structuredContinuationCanSaveOnlyTheNewStory() throws Exception {
        long sequel = db.fetchOne("insert into episode(user_id,project_id,title,episode_index) values (?,?,'追踪',2) returning id",
            alice.id(), project).get(0, Long.class);
        String path = "/api/agent/conversations/" + UUID.randomUUID();
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            if (!call.getArgument(0).equals("MAIN")) return call.callRealMethod();
            return switch (turns.getAndIncrement()) {
                case 0 -> reply("load_skill", Map.of("id", "workflow"));
                case 1 -> reply("continue_episode", Map.of("target", "CURRENT", "title", "", "output", "SCRIPT", "shotCount", 0));
                default -> throw new AssertionError("续写正文应在子任务完成后直接交付");
            };
        }).when(model).complete(anyString(), any());
        mvc.perform(multipart(path + "/messages").param("requestKey", UUID.randomUUID().toString())
            .param("projectId", Long.toString(project)).param("episodeId", Long.toString(sequel))
            .param("instruction", "接着上一集往下写，正文直接保存在这一集。先别拆镜，这一轮只要剧本。")
            .with(user(alice)).with(csrf())).andExpect(status().isOk());
        worker.runOne();
        runtime.resumeOne();

        var finished = getJson(path).path("messages").get(0);
        assertThat(finished.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(finished.path("result").path("message").asText()).contains("已保存续写正文");
        assertThat(getJson("/api/episodes/" + sequel).path("story").asText()).contains("次日清晨");
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(source);
        assertThat(getJson("/api/episodes/" + sequel + "/shots")).isEmpty();
        assertThat(db.fetchCount(db.selectFrom("episode"))).isEqualTo(2);
        assertThat(db.fetchCount(db.selectFrom("creative_turn"))).isEqualTo(1);
    }

    @Test void confirmedSuggestionsCanRenameTwoEpisodesWithoutRepeatingTheirTitles() throws Exception {
        long second = db.fetchOne("insert into episode(user_id,project_id,title,episode_index) values (?,?,'追踪',2) returning id",
            alice.id(), project).get(0, Long.class);
        doAnswer(call -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
            .put("content", "建议第一集叫《闪两下》，第二集叫《他要的暗号》。"), json.createObjectNode()))
            .when(model).complete(anyString(), any());
        chat("给前两集各想一个新集名，先只讨论", UUID.randomUUID());
        assertThat(getJson("/api/episodes/" + episode).path("title").asText()).isEqualTo("雨夜");
        assertThat(getJson("/api/episodes/" + second).path("title").asText()).isEqualTo("追踪");

        var turns = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> switch (turns.getAndIncrement()) {
            case 0 -> reply("get_status", Map.of());
            case 1 -> reply("rename_episode", Map.of("episodeNumber", 1, "title", "闪两下"));
            case 2 -> reply("rename_episode", Map.of("episodeNumber", 2, "title", "他要的暗号"));
            default -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "已改好两集的名字。"), json.createObjectNode());
        }).when(model).complete(anyString(), any());
        UUID key = UUID.randomUUID();
        var message = chat("可以，就按你建议的把两集改名", key).path("messages").get(1);
        var execution = message.path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("DONE");
        assertThat(execution.path("trace")).hasSize(3).allMatch(step -> step.path("ok").asBoolean());
        assertThat(getJson("/api/episodes/" + episode).path("title").asText()).isEqualTo("闪两下");
        assertThat(getJson("/api/episodes/" + second).path("title").asText()).isEqualTo("他要的暗号");
        assertThat(db.fetchOne("select request from agent_model_call where run_id=? order by round limit 1",
            UUID.fromString(execution.path("id").asText())).get(0, String.class)).contains("闪两下", "他要的暗号");
        clearInvocations(model);
        assertThat(chat("可以，就按你建议的把两集改名", key).path("messages")).hasSize(2);
        verifyNoInteractions(model);
    }

    @Test void delegatedNamingCanApplyAnAgentChosenTitle() throws Exception {
        var once = new AtomicBoolean();
        doAnswer(call -> once.compareAndSet(false, true)
            ? reply("rename_episode", Map.of("episodeNumber", 0, "title", "闪两下"))
            : new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "本集已改名为《闪两下》。"), json.createObjectNode()))
            .when(model).complete(anyString(), any());
        var execution = chat("帮当前集取一个更贴合剧情的名字，直接改好", UUID.randomUUID())
            .path("messages").get(0).path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("DONE");
        assertThat(execution.path("trace")).hasSize(1).allMatch(step -> step.path("ok").asBoolean());
        assertThat(getJson("/api/episodes/" + episode).path("title").asText()).isEqualTo("闪两下");
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).isEqualTo(source);
    }

    @Test void discussionCannotApplySuggestedEpisodeTitle() throws Exception {
        var once = new AtomicBoolean();
        doAnswer(call -> once.compareAndSet(false, true)
            ? reply("rename_episode", Map.of("episodeNumber", 0, "title", "闪两下"))
            : new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "建议本集叫《闪两下》。"), json.createObjectNode()))
            .when(model).complete(anyString(), any());
        var execution = chat("给本集想一个新名字，只讨论", UUID.randomUUID())
            .path("messages").get(0).path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("FAILED");
        assertThat(execution.path("trace")).hasSize(1);
        assertThat(execution.path("trace").get(0).path("ok").asBoolean()).isFalse();
        assertThat(execution.path("trace").get(0).path("message").asText()).contains("只想讨论或查询");
        assertThat(getJson("/api/episodes/" + episode).path("title").asText()).isEqualTo("雨夜");
    }

    @Test void discussionCanReadStoryButCannotCreateAnEpisode() throws Exception {
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> switch (turns.getAndIncrement()) {
            case 0 -> reply("create_empty_episode", Map.of("title", ""));
            case 1 -> reply("read_episode_story", Map.of("episodeNumber", 0, "offset", 0));
            default -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "可以继续。沈夜收到纸条，可以从长街的警告往下写。"), json.createObjectNode());
        }).when(model).complete(anyString(), any());
        var message = chat("可以接着这一集吗？我只是问一下。", UUID.randomUUID()).path("messages").get(0);
        var execution = message.path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("DONE");
        assertThat(execution.path("trace").get(0).path("ok").asBoolean()).isFalse();
        assertThat(execution.path("trace").get(1).path("ok").asBoolean()).isTrue();
        assertThat(db.fetchOne("select result_text from agent_tool_call where run_id=? and name='read_episode_story'",
            UUID.fromString(execution.path("id").asText())).get(0, String.class)).contains(source);
        assertThat(db.fetchCount(db.selectFrom("episode"))).isEqualTo(1);
    }

    @Test void childReceivesValidationErrorAndRepairsItsOwnDraft() throws Exception {
        var injected = new AtomicBoolean();
        doAnswer(call -> {
            var reply = (AgentLoopModel.Reply) call.callRealMethod();
            if (call.getArgument(0).equals("SCRIPT") && reply.message().path("tool_calls").path(0).path("function").path("name").asText().equals("submit_draft")
                && injected.compareAndSet(false, true)) return reply("submit_draft", Map.of("draft", Map.of("script","短稿","summary","待修复")));
            return reply;
        }).when(model).complete(anyString(), any());
        var turn = postJson(creative + "/script", Map.of("requestKey",UUID.randomUUID()));
        UUID id = UUID.fromString(turn.path("id").asText());
        worker.runOne();
        assertThat(runtime.view(alice.id(), id).state()).isEqualTo("DONE");
        var submissions = db.fetch("select result from agent_tool_call where run_id=? and name='submit_draft' order by id", id);
        assertThat(submissions).hasSize(2);
        assertThat(submissions.get(0).get(0, String.class)).contains("false", "32000");
        assertThat(submissions.get(1).get(0, String.class)).contains("true", "READY");
        assertThat(db.fetchOne("select request from agent_model_call where run_id=? order by round desc limit 1", id).get(0, String.class))
            .contains("tool_call_id", "32000", "false");
        assertThat(getJson(creative + "/script/" + id).path("script").asText()).isEqualTo(source);
    }

    @Test void childCannotUseMainToolsAndThenRecoversWithinItsAllowlist() throws Exception {
        var once = new AtomicBoolean();
        doAnswer(call -> call.getArgument(0).equals("SCRIPT") && once.compareAndSet(false,true)
            ? reply("execute_action", Map.of("instruction","确认全部镜头")) : call.callRealMethod()).when(model).complete(anyString(), any());
        UUID id = UUID.fromString(postJson(creative + "/script", Map.of("requestKey",UUID.randomUUID())).path("id").asText());
        worker.runOne();
        assertThat(runtime.view(alice.id(), id).state()).isEqualTo("DONE");
        assertThat(runtime.view(alice.id(), id).trace().get(0).ok()).isFalse();
        assertThat(runtime.view(alice.id(), id).trace().get(0).message()).contains("当前角色不能使用");
        assertThat(db.fetchCount(db.selectFrom("agent_command_receipt"))).isZero();
    }

    @Test void endlessModelStopsAtRoundBudgetWithoutPublishingDraft() throws Exception {
        doAnswer(call -> call.getArgument(0).equals("SCRIPT") ? reply("load_skill",Map.of("id","script")) : call.callRealMethod())
            .when(model).complete(anyString(), any());
        UUID id = UUID.fromString(postJson(creative + "/script", Map.of("requestKey",UUID.randomUUID())).path("id").asText());
        worker.runOne();
        assertThat(runtime.view(alice.id(), id).state()).isEqualTo("FAILED");
        assertThat(runtime.view(alice.id(), id).modelRounds()).isEqualTo(AgentRuntime.MAX_ROUNDS);
        assertThat(getJson(creative).path("script").path("state").asText()).isEqualTo("FAILED");
        assertThat(db.fetchOne("select result from creative_turn where id=?",id).get(0)).isNull();
    }

    @Test void committedToolResultIsReplayedAfterInterruptionWithoutExecutingItAgain() throws Exception {
        var message = chat("把项目风格改为写实", UUID.randomUUID()).path("messages").get(0);
        UUID id = UUID.fromString(message.path("execution").path("id").asText());
        assertThat(runtime.view(alice.id(), id).state()).isEqualTo("DONE");
        long receipts = db.fetchCount(db.selectFrom("agent_command_receipt"));
        var row = db.fetchOne("select messages,model_rounds from agent_run where id=?",id);
        var history = (ArrayNode) json.readTree(row.get("messages",String.class));
        history.remove(history.size()-1); // Simulated process death after tool commit, before final model request.
        db.execute("update agent_run set state='QUEUED',messages=?::jsonb,model_rounds=model_rounds-1 where id=?",json.writeValueAsString(history),id);
        runtime.drive(id);
        assertThat(runtime.view(alice.id(),id).state()).isEqualTo("DONE");
        assertThat(db.fetchCount(db.selectFrom("agent_command_receipt"))).isEqualTo(receipts);
        assertThat(toolNames(id).stream().filter("execute_action"::equals).count()).isEqualTo(1);
    }

    @Test void repeatedWriteWithNewCallIdReusesTheBusinessReceipt() throws Exception {
        var repeated = new AtomicBoolean();
        doAnswer(call -> {
            var reply = (AgentLoopModel.Reply) call.callRealMethod();
            if (reply.message().path("tool_calls").isMissingNode() && repeated.compareAndSet(false,true))
                return reply("execute_action",Map.of("instruction","把项目风格改为写实"));
            return reply;
        }).when(model).complete(anyString(), any());
        var message = chat("把项目风格改为写实",UUID.randomUUID()).path("messages").get(0);
        UUID id = UUID.fromString(message.path("execution").path("id").asText());
        assertThat(toolNames(id).stream().filter("execute_action"::equals).count()).isEqualTo(2);
        assertThat(db.fetchCount(db.selectFrom("agent_command_receipt"))).isEqualTo(1);
    }

    @Test void lostRealRequestIsMarkedUnknownWithoutAnotherProviderCall() throws Exception {
        var message = chat("继续",UUID.randomUUID()).path("messages").get(0);
        UUID id = UUID.fromString(message.path("execution").path("id").asText());
        db.execute("update agent_run set provider='openai-compatible',state='RUNNING',lease_id=?,lease_until=clock_timestamp()-interval '1 second' where id=?",UUID.randomUUID(),id);
        db.execute("update agent_model_call set state='RUNNING' where run_id=? and round=1",id);
        clearInvocations(model);
        runtime.drive(id);
        assertThat(runtime.view(alice.id(),id).state()).isEqualTo("UNKNOWN");
        verifyNoInteractions(model);
    }

    @Test void messageAndRunAreCommittedBeforeTheFirstModelRequest() throws Exception {
        var seen = new AtomicBoolean();
        UUID key = UUID.randomUUID();
        doAnswer(call -> {
            assertThat(db.fetchOne("select agent_run_id from agent_chat_message where conversation_id=? and request_key=?",conversation,key)).isNotNull();
            seen.set(true);
            return call.callRealMethod();
        }).when(model).complete(anyString(),any());
        assertThat(chat("继续",key).path("messages").get(0).path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(seen).isTrue();
    }

    @Test void changingAnAttachmentMessageToACommandCannotExecuteBeforeReplayRejection() throws Exception {
        UUID key = UUID.randomUUID();
        long message = db.fetchOne("""
            insert into agent_chat_message(conversation_id,request_key,instruction,project_id,episode_id)
            values (?,?,'图片备注',?,?) returning id
            """,conversation,key,project,episode).get(0,Long.class);
        db.execute("insert into agent_chat_image(message_id,name,media_type,content) values (?,'fixture.png','image/png',?::bytea)",message,new byte[]{1});
        clearInvocations(model);
        mvc.perform(multipart("/api/agent/conversations/"+conversation+"/messages").param("requestKey",key.toString())
            .param("projectId",Long.toString(project)).param("episodeId",Long.toString(episode)).param("instruction","把项目风格改为写实")
            .with(user(alice)).with(csrf())).andExpect(status().isConflict());
        verifyNoInteractions(model);
        assertThat(db.fetchCount(db.selectFrom("agent_command_receipt"))).isZero();
    }

    private AgentLoopModel.Reply reply(String name, Map<String,?> args) throws Exception {
        return new AgentLoopModel.Reply(json.valueToTree(Map.of("role","assistant","content","","tool_calls",List.of(Map.of(
            "id","test_"+UUID.randomUUID(),"type","function","function",Map.of("name",name,"arguments",json.writeValueAsString(args)))))),json.createObjectNode());
    }
    private List<String> toolNames(UUID run) { return db.fetch("select name from agent_tool_call where run_id=? order by id",run).getValues(0,String.class); }
    private JsonNode chat(String instruction, UUID key) throws Exception {
        return json.readTree(mvc.perform(multipart("/api/agent/conversations/"+conversation+"/messages").param("requestKey",key.toString())
            .param("projectId",Long.toString(project)).param("episodeId",Long.toString(episode)).param("instruction",instruction)
            .with(user(alice)).with(csrf())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    private JsonNode projectChat(long projectId, UUID session, String instruction) throws Exception {
        return json.readTree(mvc.perform(multipart("/api/agent/conversations/" + session + "/messages")
            .param("requestKey", UUID.randomUUID().toString()).param("projectId", Long.toString(projectId)).param("instruction", instruction)
            .with(user(alice)).with(csrf())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    private JsonNode postJson(String path, Object body) throws Exception {
        var call = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).with(user(alice)).with(csrf());
        if (body != null) call.contentType("application/json").content(json.writeValueAsString(body));
        return json.readTree(mvc.perform(call).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    private JsonNode getJson(String path) throws Exception {
        return json.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path).with(user(alice))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    private Viewer viewer(String email) {
        return new Viewer(db.fetchOne("insert into app_user(email,password_hash) values (?,'unused') returning id",email).get(0,Long.class),email,"unused");
    }
}
