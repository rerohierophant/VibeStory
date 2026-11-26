package com.vibestory.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibestory.agent.CreativeWorker;
import com.vibestory.auth.Viewer;
import com.vibestory.breakdown.BreakdownService;
import com.vibestory.provider.MockTextProvider;
import com.vibestory.provider.ProviderException;
import java.util.Map;
import java.util.UUID;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"vibestory.worker.enabled=false", "vibestory.mock-only=true"})
@AutoConfigureMockMvc
class CreativeWorkflowsIntegrationTest extends PostgresSupport {
    @Autowired DSLContext db;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired CreativeWorker worker;
    @Autowired BreakdownService breakdowns;
    @Autowired TaskStore store;
    @Autowired TaskService tasks;
    @Autowired MockTextProvider text;
    Viewer alice;
    Viewer bob;
    long project;
    String base;

    @BeforeEach void setup() {
        resetDatabase(db);
        alice = viewer("alice@creative.test");
        bob = viewer("bob@creative.test");
        project = db.fetchOne("insert into project(user_id,name,visual_type) values (?,'整稿','realistic') returning id", alice.id()).get(0, Long.class);
        base = "/api/projects/" + project + "/creative";
    }

    @Test void wholeDraftAndIndependentChildSessionsUseTheSameWorkflowFromPageAndChat() throws Exception {
        String first = "第一集 雨夜\n沈夜走进雨夜街道，便利店的灯亮着，窗上映出旧纸条。\n";
        String last = "第二集 旧宅\n许星遥推开旧宅的门，发现屋里摆着一盏从未见过的灯。";
        String manuscript = first + "\n" + last;
        var source = postJson(base + "/source", Map.of("requestKey", UUID.randomUUID(), "name", "整部.txt", "text", manuscript));
        var planning = chat(UUID.randomUUID().toString(), null, "规划项目分集");
        assertThat(planning.toString()).contains("已登记项目分集规划").doesNotContain(manuscript);
        worker.runOne();
        var plan = getJson(base).path("plan");
        String planId = plan.path("id").asText();
        assertThat(plan.path("state").asText()).isEqualTo("READY");
        var preview = getJson(base + "/plan/" + planId).path("episodes");
        assertThat(preview).hasSize(2);
        assertThat(preview.get(0).path("start").asInt()).isZero();
        assertThat(preview.get(0).path("end").asInt()).isEqualTo(preview.get(1).path("start").asInt());
        assertThat(preview.get(1).path("end").asInt()).isEqualTo(manuscript.length());

        var accepted = postJson(base + "/plan/" + planId + "/accept", null);
        var applied = accepted.path("appliedIds");
        assertThat(applied).hasSize(2);
        assertThat(postJson(base + "/plan/" + planId + "/accept", null).path("appliedIds")).isEqualTo(applied);
        String episode = applied.get(0).asText();
        String path = "/api/episodes/" + episode + "/creative";
        assertThat(db.fetchOne("select source_id from creative_episode_source where episode_id=?", Long.parseLong(episode)).get(0, String.class))
            .isEqualTo(source.path("id").asText());
        assertThat(getJson("/api/episodes/" + episode).path("story").asText()).startsWith(first);

        var session = postJson(path + "/session", null);
        assertThat(postJson(path + "/session", null)).isEqualTo(session);
        String main = session.path("mainSessionId").asText();
        String scriptSession = session.path("scriptSessionId").asText();
        String boardSession = session.path("storyboardSessionId").asText();
        assertThat(new java.util.HashSet<>(java.util.List.of(main, scriptSession, boardSession))).hasSize(3);
        assertThat(chat(main, episode, "整理本集剧本").toString()).contains("已派发剧本子 Agent");
        worker.runOne();
        var script = getJson(path).path("script");
        String scriptId = script.path("id").asText();
        assertThat(script.path("sessionId").asText()).isEqualTo(scriptSession);
        assertThat(script.path("state").asText()).isEqualTo("READY");
        assertThat(getJson(path).toString()).doesNotContain("旧纸条");
        assertThat(getJson(path + "/script/" + scriptId).path("script").asText()).contains("旧纸条").doesNotContain("旧宅");
        assertThat(chat(main, episode, "继续").toString()).contains("剧本已就绪").doesNotContain("旧纸条");

        var board = postJson(path + "/storyboard", Map.of("requestKey", UUID.randomUUID(), "scriptId", scriptId));
        String boardId = board.path("id").asText();
        assertThat(board.path("sessionId").asText()).isEqualTo(boardSession);
        worker.runOne();
        assertThat(getJson(path + "/storyboard/" + boardId).path("shots")).isNotEmpty();
        mvc.perform(get(path + "/storyboard/" + boardId).with(user(bob))).andExpect(status().isNotFound());
        mvc.perform(multipart("/api/agent/conversations/" + main + "/messages")
            .param("projectId", Long.toString(project)).param("episodeId", applied.get(1).asText())
            .param("requestKey", UUID.randomUUID().toString()).param("instruction", "继续").with(user(alice)).with(csrf()))
            .andExpect(status().isNotFound());

        chat(main, episode, "整理本集剧本：保留主要台词");
        worker.runOne();
        var revised = getJson(path).path("script");
        assertThat(revised.path("previousId").asText()).isEqualTo(scriptId);
        assertThat(revised.path("sessionId").asText()).isEqualTo(scriptSession);
        mvc.perform(post(path + "/storyboard/" + boardId + "/apply").with(user(alice)).with(csrf())).andExpect(status().isConflict());
        chat(main, episode, "规划本集分镜：加强开场构图");
        worker.runOne();
        var replacement = getJson(path).path("storyboard");
        assertThat(replacement.path("scriptId")).isEqualTo(revised.path("id"));
        var reply = chat(main, episode, "应用分镜草案 " + replacement.path("id").asText());
        assertThat(reply.toString()).contains("已应用分镜草案");
        assertThat(getJson(path).path("storyboard").path("state").asText()).isEqualTo("APPLIED");
        assertThat(getJson("/api/episodes/" + episode + "/shots")).isNotEmpty();
    }

    @Test void deletionRemovesCreativeDescendantsWithoutForeignKeys() throws Exception {
        assertThat(db.fetchCount(db.selectOne().from("pg_constraint")
            .where("contype='f' and connamespace=current_schema()::regnamespace"))).isZero();
        String idea = "夜班店员看见旧钟每天停在同一刻。";
        postJson(base + "/source", Map.of("requestKey", UUID.randomUUID(), "name", "想法", "text", idea, "kind", "IDEA"));
        var plan = postJson(base + "/plan", Map.of("requestKey", UUID.randomUUID()));
        worker.runOne();
        String episode = postJson(base + "/plan/" + plan.path("id").asText() + "/accept", null)
            .path("appliedIds").get(0).asText();
        String session = postJson("/api/episodes/" + episode + "/creative/session", null).path("mainSessionId").asText();
        chat(session, episode, "整理本集剧本");
        worker.runOne();
        assertThat(db.fetchCount(db.selectFrom("agent_run"))).isPositive();
        assertThat(db.fetchCount(db.selectFrom("agent_tool_call"))).isPositive();

        mvc.perform(delete("/api/episodes/" + episode).with(user(alice)).with(csrf())).andExpect(status().isNoContent());
        for (var table : java.util.List.of("agent_run", "agent_model_call", "agent_tool_call", "agent_chat_message",
                "agent_conversation", "creative_episode_source")) {
            assertThat(db.fetchCount(db.selectFrom(table))).as(table).isZero();
        }
        assertThat(getJson(base).path("source").path("ideaText").asText()).isEqualTo(idea);
        assertThat(db.fetchCount(db.selectFrom("creative_turn"))).isEqualTo(1); // Project plan survives.

        mvc.perform(delete("/api/projects/" + project).with(user(alice)).with(csrf())).andExpect(status().isNoContent());
        for (var table : java.util.List.of("creative_source", "creative_session", "creative_turn", "project")) {
            assertThat(db.fetchCount(db.selectFrom(table))).as(table).isZero();
        }
    }

    @Test void longSourceCheckpointsWindowAndCannotApplyAfterReplacement() throws Exception {
        String manuscript = "雨夜长街。".repeat(1250) + "\n" + "许星遥走进长廊。".repeat(1000);
        postJson(base + "/source", Map.of("requestKey", UUID.randomUUID(), "name", "长稿.md", "text", manuscript));
        var turn = postJson(base + "/plan", Map.of("requestKey", UUID.randomUUID()));
        String id = turn.path("id").asText();
        worker.runOne();
        assertThat(getJson(base).path("plan").path("state").asText()).isEqualTo("QUEUED");
        assertThat(db.fetchOne("select cursor from creative_turn where id=?", UUID.fromString(id)).get(0, Integer.class)).isGreaterThan(0);
        for (int i = 0; i < 4; i++) worker.runOne();
        var draft = getJson(base + "/plan/" + id).path("episodes");
        assertThat(draft.size()).isGreaterThan(1);
        assertThat(draft.get(draft.size() - 1).path("end").asInt()).isEqualTo(manuscript.length());
        postJson(base + "/source", Map.of("requestKey", UUID.randomUUID(), "name", "新版.md", "text", manuscript + "新的结尾。"));
        mvc.perform(post(base + "/plan/" + id + "/accept").with(user(alice)).with(csrf())).andExpect(status().isConflict());
        assertThat(db.fetchCount(org.jooq.impl.DSL.table("episode"))).isZero();
    }

    @Test void confirmingThreeEpisodesQueuesExactlyFiveShotsEachAndRetryKeepsTheFrozenCount() throws Exception {
        String manuscript = "第一集 雨夜\n沈夜走进雨夜街道，听到背后有人叫他的名字，却没有看见任何人。\n\n"
            + "第二集 旧宅\n许星遥推开旧宅的门，屋里摆着一盏陌生的灯，窗边留下昨天的脚印。\n\n"
            + "第三集 真相\n沈夜回到便利店，收银台上摆着旧纸条，两人终于认出了留下纸条的人。";
        postJson(base + "/source", Map.of("requestKey", UUID.randomUUID(), "name", "三集.txt", "text", manuscript));
        String plan = postJson(base + "/plan", Map.of("requestKey", UUID.randomUUID(), "instruction", "每集五个分镜"))
            .path("id").asText();
        worker.runOne();
        var revisionKey = UUID.randomUUID();
        var revisionRequest = Map.of("requestKey", revisionKey, "instruction", "把结尾改得更悬疑");
        plan = postJson(base + "/plan", revisionRequest).path("id").asText();
        assertThat(postJson(base + "/plan", revisionRequest).path("id").asText()).isEqualTo(plan);
        worker.runOne();
        var preview = getJson(base + "/plan/" + plan);
        assertThat(preview.path("episodes")).hasSize(3);
        assertThat(preview.path("planShots").asBoolean()).isTrue();
        assertThat(preview.path("shotsPerEpisode").asInt()).isEqualTo(5);
        assertThat(db.fetchCount(db.selectFrom("task"))).isZero();
        var accepted = postJson(base + "/plan/" + plan + "/accept", null);
        assertThat(postJson(base + "/plan/" + plan + "/accept", null)).isEqualTo(accepted);
        assertThat(accepted.path("summary").asText()).contains("每集 5 个分镜");
        assertThat(accepted.path("appliedIds")).hasSize(3);
        assertThat(db.fetchCount(db.selectFrom("task"))).isEqualTo(3);
        assertThat(db.fetch("select breakdown_state from episode where project_id=?", project).getValues(0, String.class))
            .containsOnly("RUNNING");

        var failed = store.claim("plan-follow-on").orElseThrow();
        assertThat(breakdowns.input(failed.input()).requestedShotCount()).isEqualTo(5);
        store.fail(failed, failed.version(), new ProviderException("TEXT_INVALID_OUTPUT", "分镜数量不符", true, false));
        tasks.retry(alice.id(), failed.taskId(), false);
        for (int i = 0; i < 3; i++) {
            var lease = store.claim("resumed-plan-worker").orElseThrow();
            var input = breakdowns.input(lease.input());
            assertThat(input.requestedShotCount()).isEqualTo(5);
            assertThat(input.storyRevision()).isEqualTo(1);
            assertThat(store.succeedBreakdown(lease, lease.version(), text.generate(input))).isTrue();
        }
        assertThat(store.claim("plan-finished")).isEmpty();
        for (var episode : accepted.path("appliedIds")) {
            assertThat(getJson("/api/episodes/" + episode.asText() + "/shots")).hasSize(5);
            assertThat(db.fetchOne("select draft_id from creative_episode_source where episode_id=?", episode.asLong())
                .get(0, UUID.class)).isEqualTo(UUID.fromString(plan));
        }
        assertThat(postJson(base + "/plan/" + plan + "/accept", null).path("appliedIds")).isEqualTo(accepted.path("appliedIds"));
        assertThat(db.fetchCount(db.selectFrom("task"))).isEqualTo(3);
        assertThat(db.fetch("select type,status from task").getValues("type", String.class)).containsOnly("BREAKDOWN");
        assertThat(db.fetch("select status from task").getValues(0, String.class)).containsOnly("SUCCEEDED");
    }

    @Test void revisedPlanCanOptOutOfPreviouslyRequestedShots() throws Exception {
        postJson(base + "/source", Map.of("requestKey", UUID.randomUUID(), "name", "故事想法", "kind", "IDEA",
            "text", "送水工在七楼空房外听见水声和敲击声，开门后屋内却空无一人。每集5个分镜。"));
        String plan = postJson(base + "/plan", Map.of("requestKey", UUID.randomUUID(), "instruction", "先不要拆分镜，只要剧本"))
            .path("id").asText();
        worker.runOne();
        assertThat(getJson(base + "/plan/" + plan).path("planShots").asBoolean()).isFalse();
        postJson(base + "/plan/" + plan + "/accept", null);
        assertThat(db.fetchCount(db.selectFrom("task"))).isZero();
    }

    @Test void ideaCreatesReviewableScriptAndAddsOnlyMissingAssetsOnConfirmation() throws Exception {
        String idea = "邮差收到一封写给自己的旧信，决定沿着信中的地址追查。\n角色：叶舟、叶舟\n场景：旧邮局";
        var source = postJson(base + "/source", Map.of("requestKey", UUID.randomUUID(), "name", "故事想法", "text", idea, "kind", "IDEA"));
        assertThat(getJson(base).path("source").path("kind").asText()).isEqualTo("IDEA");
        db.execute("insert into character_asset(user_id,project_id,name,description) values (?,?,'叶舟','用户已有设定')", alice.id(), project);
        String id = postJson(base + "/plan", Map.of("requestKey", UUID.randomUUID())).path("id").asText();
        String previewPath = base + "/plan/" + id;
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var execution = executor.submit(worker::runOne);
            JsonNode progress = getJson(base);
            while (progress.path("planPreviewText").asText("").isEmpty() && !execution.isDone()) {
                Thread.sleep(25);
                progress = getJson(base);
            }
            assertThat(progress.path("plan").path("state").asText()).isEqualTo("RUNNING");
            assertThat(progress.path("planPreviewText").asText()).contains("故事的开端");
            mvc.perform(get(base).with(user(bob))).andExpect(status().isNotFound());
            mvc.perform(post(previewPath + "/accept").with(user(alice)).with(csrf())).andExpect(status().isConflict());
            execution.get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertThat(getJson(base).path("planPreviewText").asText("")).isEmpty();
        var preview = getJson(previewPath);
        var script = preview.path("episodes").get(0);
        assertThat(script.path("story").asText()).contains(idea, "【转折】");
        assertThat(script.path("start").isNull() || script.path("start").isMissingNode()).isTrue();
        assertThat(preview.path("characters")).hasSize(1);
        assertThat(preview.path("scenes").get(0).path("name").asText()).isEqualTo("旧邮局");
        assertThat(db.fetchCount(org.jooq.impl.DSL.table("episode"))).isZero();
        assertThat(db.fetchCount(org.jooq.impl.DSL.table("scene_asset"))).isZero();
        mvc.perform(get(previewPath).with(user(bob))).andExpect(status().isNotFound());
        mvc.perform(post(previewPath + "/accept").with(user(bob)).with(csrf())).andExpect(status().isNotFound());

        var accepted = postJson(previewPath + "/accept", null);
        assertThat(postJson(previewPath + "/accept", null)).isEqualTo(accepted);
        String episodeId = accepted.path("appliedIds").get(0).asText();
        assertThat(getJson("/api/episodes/" + episodeId).path("story")).isEqualTo(script.path("story"));
        var provenance = db.fetchOne("select source_id,draft_id from creative_episode_source where episode_id=?", Long.parseLong(episodeId));
        assertThat(provenance.get("source_id", String.class)).isEqualTo(source.path("id").asText());
        assertThat(provenance.get("draft_id", UUID.class)).isEqualTo(UUID.fromString(id));
        assertThat(db.fetch("select description from character_asset where project_id=?", project).getValues(0, String.class))
            .containsExactly("用户已有设定");
        assertThat(db.fetch("select name from scene_asset where project_id=?", project).getValues(0, String.class)).containsExactly("旧邮局");
        assertThat(db.fetchCount(org.jooq.impl.DSL.table("asset_version"))).isZero();
    }

    private JsonNode chat(String conversation, String episode, String instruction) throws Exception {
        var request = multipart("/api/agent/conversations/" + conversation + "/messages")
            .param("projectId", Long.toString(project)).param("requestKey", UUID.randomUUID().toString()).param("instruction", instruction);
        if (episode != null) request.param("episodeId", episode);
        return json.readTree(mvc.perform(request.with(user(alice)).with(csrf())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode postJson(String url, Object payload) throws Exception {
        var request = post(url).with(user(alice)).with(csrf());
        if (payload != null) request.contentType("application/json").content(json.writeValueAsString(payload));
        return json.readTree(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode getJson(String url) throws Exception {
        return json.readTree(mvc.perform(get(url).with(user(alice))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private Viewer viewer(String email) {
        long id = db.fetchOne("insert into app_user(email,password_hash) values (?,'unused') returning id", email).get(0, Long.class);
        return new Viewer(id, email, "unused");
    }
}
