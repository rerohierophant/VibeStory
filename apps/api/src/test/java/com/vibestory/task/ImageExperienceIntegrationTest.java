package com.vibestory.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibestory.agent.AgentLoopModel;
import com.vibestory.auth.Viewer;
import com.vibestory.common.ApiException;
import com.vibestory.experience.ImageCreationService;
import com.vibestory.experience.ImageExperience;
import com.vibestory.experience.ImageExperience.*;
import com.vibestory.image.ImageTaskService;
import com.vibestory.provider.MockImageProvider;
import com.vibestory.provider.ImageProvider;
import com.vibestory.provider.ImageProviders;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"vibestory.worker.enabled=false", "vibestory.mock.delay=0ms", "vibestory.mock-only=true"})
@AutoConfigureMockMvc
class ImageExperienceIntegrationTest extends PostgresSupport {
    @Autowired DSLContext db;
    @Autowired ObjectMapper json;
    @Autowired ImageTaskService images;
    @Autowired ImageCreationService creation;
    @Autowired ImageExperience experience;
    @Autowired TaskStore store;
    @Autowired MockImageProvider mock;
    @Autowired MockMvc mvc;
    @MockitoSpyBean ImageProviders providers;
    @MockitoSpyBean AgentLoopModel model;
    Viewer owner, other;
    long project, episode, shot, second;

    @BeforeEach void setup() {
        resetDatabase(db);
        owner = account("learning@image.test");
        other = account("other@image.test");
        project = project("雨夜");
        episode = episode(project);
        shot = shot(project, episode, 1, "沈夜走进雨巷");
        second = shot(project, episode, 2, "纸条落在地上");
    }

    @Test void correctionRetainsEvidenceAndRequiresExplicitSatisfactionBeforeRemembering() throws Exception {
        long original = Long.parseLong(images.submitShot(owner.id(), shot, null).taskId());
        finish();
        var made = create(shot, original, "脸自然一点，服装低饱和");
        assertThat(made.sourceUrl()).isNotNull();
        assertThat(made.learning().sourceTaskId()).isEqualTo(Long.toString(original));
        assertThat(made.prompt()).contains("沈夜走进雨巷", "脸自然一点");
        assertThatThrownBy(() -> experience.decide(owner.id(), made.id(), Decision.ACCEPTED)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> experience.remember(owner.id(), made.id(), new Remember(Scope.USER, "自然面容"))).isInstanceOf(ApiException.class);
        finish();
        experience.decide(owner.id(), made.id(), Decision.ACCEPTED);
        var preference = experience.remember(owner.id(), made.id(), new Remember(Scope.PROJECT, "人物面容自然，服装低饱和"));
        assertThat(experience.remember(owner.id(), made.id(), new Remember(Scope.PROJECT, preference.rule())).id()).isEqualTo(preference.id());
        long next = Long.parseLong(images.submitShot(owner.id(), second, "after-feedback").taskId());
        assertThat(snapshot(next).learning().preferences()).hasSize(1);
        assertThat(snapshot(next).prompt()).contains(preference.rule());
        assertThat(snapshot(original).learning()).isNull();
        assertThat(experience.context(owner.id(), TargetType.SHOT, shot).creations().getFirst().decision()).isEqualTo("ACCEPTED");
        mvc.perform(get("/api/image-experience/targets/SHOT/" + shot).with(user(owner))).andExpect(status().isOk())
            .andExpect(jsonPath("$.creations[0].sourceTaskId").value(Long.toString(original)))
            .andExpect(jsonPath("$.creations[0].resultUrl").isNotEmpty());
    }

    @Test void targetProjectAndPersonalPreferencesHaveDifferentReachAndNeverEnterTeamMedia() throws Exception {
        var accepted = accepted();
        experience.remember(owner.id(), accepted.id(), new Remember(Scope.TARGET, "只此镜头的红伞"));
        experience.remember(owner.id(), accepted.id(), new Remember(Scope.PROJECT, "本项目冷色调"));
        experience.remember(owner.id(), accepted.id(), new Remember(Scope.USER, "个人偏好柔光"));
        var local = snapshot(Long.parseLong(images.submitShot(owner.id(), shot, "local").taskId()));
        assertThat(local.prompt()).contains("红伞", "冷色调", "柔光");
        var sibling = snapshot(Long.parseLong(images.submitShot(owner.id(), second, "sibling").taskId()));
        assertThat(sibling.prompt()).contains("冷色调", "柔光").doesNotContain("红伞");
        long another = project("夏日");
        long destination = shot(another, episode(another), 1, "许星遥站在花园");
        assertThat(snapshot(Long.parseLong(images.submitShot(owner.id(), destination, "other-project").taskId())).prompt())
            .contains("柔光").doesNotContain("红伞", "冷色调");
        long character = db.fetchOne("insert into character_asset(user_id,project_id,name) values (?,?,'许星遥') returning id", owner.id(), another).get(0, Long.class);
        assertThat(snapshot(Long.parseLong(images.submitAsset(owner.id(), true, character, "character").taskId())).learning()).isNull();
        long team = db.fetchOne("insert into team(name) values ('协作') returning id").get(0, Long.class);
        db.execute("update project set team_id=? where id=?", team, another);
        assertThat(snapshot(Long.parseLong(images.submitShot(owner.id(), destination, "team").taskId())).learning()).isNull();
        assertThatThrownBy(() -> experience.context(owner.id(), TargetType.SHOT, destination)).isInstanceOf(ApiException.class);
    }

    @Test void concurrentReplayAndReplayAfterCompletionKeepOneCreationAndOneTask() throws Exception {
        var request = new ImageCreationService.Request(UUID.randomUUID(), TargetType.SHOT, shot, null, "低饱和", null, Map.of());
        Creation first;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = pool.submit(() -> creation.create(owner.id(), request));
            var two = pool.submit(() -> creation.create(owner.id(), request));
            first = one.get(10, TimeUnit.SECONDS);
            assertThat(two.get(10, TimeUnit.SECONDS).id()).isEqualTo(first.id());
        }
        finish();
        assertThat(creation.create(owner.id(), request).taskId()).isEqualTo(first.taskId());
        assertThat(db.fetchCount(db.selectFrom("task"))).isEqualTo(1);
        assertThat(db.fetchCount(db.selectFrom("image_creation"))).isEqualTo(1);
        assertThatThrownBy(() -> creation.create(owner.id(), new ImageCreationService.Request(request.requestKey(), TargetType.SHOT, shot,
            null, "完全不同要求", null, Map.of()))).isInstanceOf(ApiException.class);
        experience.decide(owner.id(), first.id(), Decision.REJECTED);
        experience.decide(owner.id(), first.id(), Decision.REJECTED);
        assertThatThrownBy(() -> experience.decide(owner.id(), first.id(), Decision.ACCEPTED)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> experience.remember(owner.id(), first.id(), new Remember(Scope.USER, "未采纳"))).isInstanceOf(ApiException.class);
    }

    @Test void uploadedGenerationReferenceOverridesHistoricalInputWithoutChangingAssetVersions() throws Exception {
        long character = db.fetchOne("insert into character_asset(user_id,project_id,name) values (?,?,'沈夜') returning id",
            owner.id(), project).get(0, Long.class);
        long original = Long.parseLong(images.submitAsset(owner.id(), true, character, null).taskId());
        finish();
        String selected = db.fetchOne("select id from asset_version where character_id=? and is_selected", character).get(0, String.class);
        var request = new ImageCreationService.Request(UUID.randomUUID(), TargetType.CHARACTER, character, original, "柔和光线", null, Map.of());
        var data = new MockMultipartFile("request", "request.json", "application/json", json.writeValueAsBytes(request));
        byte[] png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        var reference = new MockMultipartFile("reference", "ref.png", "image/png", png);
        var response = mvc.perform(multipart("/api/image-experience/creations/with-reference").file(data).file(reference)
            .with(user(owner)).with(csrf())).andExpect(status().isAccepted()).andReturn().getResponse();
        var created = json.readTree(response.getContentAsByteArray());
        var task = snapshot(created.path("taskId").asLong());
        assertThat(task.learning().sourceTaskId()).isEqualTo(Long.toString(original));
        assertThat(task.prompt()).contains("柔和光线");
        assertThat(task.references()).hasSize(1);
        assertThat(task.guidance().usedVersionIds()).containsExactly(task.references().getFirst().versionId());
        assertThat(task.references().getFirst().versionId()).isNotEqualTo(selected);
        assertThat(creation.createWithReference(owner.id(), request, reference).id().toString()).isEqualTo(created.path("id").asText());
        mvc.perform(multipart("/api/image-experience/creations/with-reference").file(data).file(reference)
            .with(user(other)).with(csrf())).andExpect(status().isNotFound());
        var different = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", different);
        assertThatThrownBy(() -> creation.createWithReference(owner.id(), request,
            new MockMultipartFile("reference", "other.png", "image/png", different.toByteArray()))).isInstanceOf(ApiException.class);
        finish();
        assertThat(db.fetchCount(db.selectFrom("asset_version").where("character_id=? and not visible_in_library", character))).isEqualTo(1);
        assertThat(db.fetchCount(db.selectFrom("asset_version").where("character_id=? and visible_in_library", character))).isEqualTo(2);
        assertThat(db.fetchOne("select id from asset_version where character_id=? and is_selected", character).get(0, String.class)).isEqualTo(selected);
        var next = creation.create(owner.id(), new ImageCreationService.Request(UUID.randomUUID(), TargetType.CHARACTER, character,
            created.path("taskId").asLong(), "再亮一点", null, Map.of()));
        assertThat(snapshot(Long.parseLong(next.taskId())).references()).isEmpty();
    }

    @Test void unsupportedSceneReferenceIsDisabledInContextAndRejectedBeforeCreatingATask() throws Exception {
        doReturn(new ImageProvider.Capabilities(false, false, 1, false, 1500)).when(providers).capabilities("mock");
        long scene = db.fetchOne("insert into scene_asset(user_id,project_id,name) values (?,?,'雨巷') returning id",
            owner.id(), project).get(0, Long.class);
        mvc.perform(get("/api/image-experience/targets/SCENE/" + scene).with(user(owner)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.referenceUploadSupported").value(false));
        var request = new ImageCreationService.Request(UUID.randomUUID(), TargetType.SCENE, scene, null, "雾再浓一点", null, Map.of());
        var data = new MockMultipartFile("request", "request.json", "application/json", json.writeValueAsBytes(request));
        byte[] png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        var reference = new MockMultipartFile("reference", "ref.png", "image/png", png);
        mvc.perform(multipart("/api/image-experience/creations/with-reference").file(data).file(reference)
            .with(user(owner)).with(csrf())).andExpect(status().isBadRequest());
        assertThat(db.fetchCount(db.selectFrom("task"))).isZero();
        assertThat(db.fetchCount(db.selectFrom("asset_version"))).isZero();
    }

    @Test void recipeVersionsBindDestinationAssetsAndPreserveHistoricalParameters() throws Exception {
        var origin = accepted();
        var original = new SaveRecipe(UUID.randomUUID(), null, 0, TargetType.SHOT, "柔光人物", "人物自然，光线 {{lighting}}", origin.id());
        var saved = experience.saveRecipe(owner.id(), original);
        var v1 = saved.versions().getFirst();
        mvc.perform(get("/api/image-experience/recipes").with(user(owner)))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(saved.id().toString()));
        mvc.perform(get("/api/image-experience/recipes").with(user(other)))
            .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        long another = project("目的项目");
        long destination = shot(another, episode(another), 1, "许星遥在夏日花园");
        var made = creation.create(owner.id(), new ImageCreationService.Request(UUID.randomUUID(), TargetType.SHOT, destination, null,
            "生成花园人物", v1.id(), Map.of("lighting", "清晨柔光")));
        assertThat(made.prompt()).contains("许星遥在夏日花园", "光线 清晨柔光").doesNotContain("沈夜", "雨巷");
        assertThat(made.learning().recipe().version()).isEqualTo(1);
        assertThat(made.learning().recipe().parameters()).containsEntry("lighting", "清晨柔光");
        var update = new SaveRecipe(UUID.randomUUID(), saved.id(), 1, TargetType.SHOT, saved.name(), "人物自然，避免浓妆，光线 {{lighting}}", origin.id());
        assertThat(experience.saveRecipe(owner.id(), update).version()).isEqualTo(2);
        assertThat(experience.saveRecipe(owner.id(), update).versions()).hasSize(2);
        assertThat(experience.saveRecipe(owner.id(), original).version()).isEqualTo(1);
        assertThat(snapshot(Long.parseLong(made.taskId())).learning().recipe().template()).isEqualTo(v1.template());
        assertThatThrownBy(() -> experience.saveRecipe(owner.id(), new SaveRecipe(UUID.randomUUID(), saved.id(), 1, TargetType.SHOT,
            saved.name(), "旧版本覆盖", origin.id()))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> creation.create(owner.id(), new ImageCreationService.Request(UUID.randomUUID(), TargetType.SHOT, destination, null,
            "缺参数", v1.id(), Map.of()))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> creation.create(owner.id(), new ImageCreationService.Request(UUID.randomUUID(), TargetType.SHOT, destination, null,
            "多参数", v1.id(), Map.of("lighting", "清晨", "extra", "额外")))).isInstanceOf(ApiException.class);
    }

    @Test void correctionUsesTheOriginalSnapshotEvenWhenCurrentDescriptionExceedsTheProviderLimit() throws Exception {
        doReturn(new ImageProvider.Capabilities(false, false, 1, false, 300)).when(providers).capabilities("mock");
        long original = Long.parseLong(images.submitShot(owner.id(), shot, null).taskId());
        finish();
        db.execute("update shot set description=? where id=?", "新描述".repeat(200), shot);
        var corrected = create(shot, original, "光线柔和一点");
        assertThat(corrected.prompt()).contains("沈夜走进雨巷", "光线柔和一点").doesNotContain("新描述");
    }

    @Test void preferenceEditingAndDisablingLeaveSubmittedSnapshotsUntouched() throws Exception {
        var origin = accepted();
        var preference = experience.remember(owner.id(), origin.id(), new Remember(Scope.PROJECT, "不要浓妆"));
        long before = Long.parseLong(images.submitShot(owner.id(), second, "before").taskId());
        experience.editPreference(owner.id(), preference.id(), new EditPreference(1, "自然妆容", true));
        assertThatThrownBy(() -> experience.editPreference(owner.id(), preference.id(), new EditPreference(1, "旧页面要求", true))).isInstanceOf(ApiException.class);
        var edited = snapshot(Long.parseLong(images.submitShot(owner.id(), second, "edited").taskId()));
        assertThat(edited.learning().preferences().getFirst().version()).isEqualTo(2);
        assertThat(snapshot(before).prompt()).contains("不要浓妆").doesNotContain("自然妆容");
        experience.editPreference(owner.id(), preference.id(), new EditPreference(2, "自然妆容", false));
        assertThat(snapshot(Long.parseLong(images.submitShot(owner.id(), second, "disabled").taskId())).learning()).isNull();
    }

    @Test void unrelatedAccountsTargetsAndUnfinishedSourcesCannotSupplyLearningEvidence() throws Exception {
        var origin = accepted();
        mvc.perform(get("/api/image-experience/targets/SHOT/" + shot).with(user(other))).andExpect(status().isNotFound());
        mvc.perform(put("/api/image-experience/creations/" + origin.id() + "/decision").with(user(other)).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"ACCEPTED\"}")).andExpect(status().isNotFound());
        assertThatThrownBy(() -> experience.remember(other.id(), origin.id(), new Remember(Scope.USER, "偷用偏好"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> create(second, Long.parseLong(origin.taskId()), "错误来源")).isInstanceOf(ApiException.class);
        long pending = Long.parseLong(images.submitShot(owner.id(), second, "pending").taskId());
        assertThatThrownBy(() -> create(second, pending, "尚未生成")).isInstanceOf(ApiException.class);
        assertThat(db.fetchCount(db.selectFrom("image_creation"))).isEqualTo(1);
    }

    @Test void agentCorrectionAndExplicitPreferenceBecomeInputsForTheNextOrdinaryGeneration() throws Exception {
        images.submitShot(owner.id(), shot, null);
        finish();
        UUID conversation = UUID.randomUUID();
        var corrected = chat(conversation, "纠正第1镜：面容自然一点，颜色柔和一点");
        assertThat(corrected.path("messages").get(0).path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(db.fetchCount(db.selectFrom("image_creation"))).isEqualTo(1);
        finish();
        var satisfied = chat(conversation, "满意第1镜，记住为本项目偏好");
        assertThat(satisfied.path("messages").get(1).path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(db.fetchCount(db.selectFrom("image_preference"))).isEqualTo(1);
        long next = Long.parseLong(images.submitShot(owner.id(), second, "next").taskId());
        assertThat(snapshot(next).prompt()).contains("面容自然一点，颜色柔和一点");
        var tools = db.fetch("select name from agent_tool_call where name in ('generate_image','evaluate_image','remember_image_preference') order by id").getValues(0, String.class);
        assertThat(tools).containsExactly("generate_image", "evaluate_image", "remember_image_preference");
    }

    @Test void conversationalFeedbackCanSaveLearningWithoutKeywordsButStillRequiresAnAcceptedResult() throws Exception {
        var made = create(shot, null, "面容自然，颜色柔和");
        finish();
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        var preference = Map.of("id", made.id().toString(), "scope", "PROJECT", "rule", "面容自然，颜色柔和");
        doAnswer(call -> switch (turns.getAndIncrement()) {
            case 0 -> reply("remember_image_preference", preference);
            case 1 -> reply("evaluate_image", Map.of("id", made.id().toString(), "decision", "ACCEPTED"));
            case 2 -> reply("remember_image_preference", preference);
            case 3 -> reply("save_image_recipe", Map.of("id", made.id().toString(), "name", "柔和夜色", "template", "面容自然，{{lighting}}照明，颜色柔和"));
            default -> new AgentLoopModel.Reply(json.createObjectNode().put("role", "assistant")
                .put("content", "已记录评价，并保留本片的画面偏好与可复用做法。"), json.createObjectNode());
        }).when(model).complete(anyString(), any());
        var execution = chat(UUID.randomUUID(), "这版很对，以后这部片都照这个感觉来，这套做法也留着复用")
            .path("messages").get(0).path("execution");
        assertThat(execution.path("state").asText()).isEqualTo("DONE");
        var trace = execution.path("trace");
        assertThat(trace).hasSize(4);
        assertThat(trace.get(0).path("ok").asBoolean()).isFalse();
        assertThat(trace.get(0).path("message").asText()).contains("确认满意");
        for (int index = 1; index < 4; index++) assertThat(trace.get(index).path("ok").asBoolean()).isTrue();
        assertThat(experience.creation(owner.id(), made.id()).decision()).isEqualTo("ACCEPTED");
        assertThat(db.fetchOne("select scope from image_preference").get(0, String.class)).isEqualTo("PROJECT");
        assertThat(db.fetchCount(db.selectFrom("image_recipe"))).isEqualTo(1);
    }

    @Test void demoPromptSavesSelectedOrdinaryCandidateAndCanReuseItsRecipe() throws Exception {
        String selectedTask = images.submitShot(owner.id(), second, null).taskId();
        finish();
        images.submitShot(owner.id(), second, "another-candidate");
        finish();
        assertThat(experience.context(owner.id(), TargetType.SHOT, second).creations()).isEmpty();
        UUID conversation = UUID.randomUUID();
        mvc.perform(multipart("/api/agent/conversations/" + conversation + "/messages/stream").with(user(owner)).with(csrf())
            .param("requestKey", UUID.randomUUID().toString()).param("instruction", "这个第二个分镜我还挺满意的，你把它保存成创作配方吧")
            .param("projectId", Long.toString(project)).param("episodeId", Long.toString(episode))).andExpect(status().isOk())
            .andExpect(content().string(org.hamcrest.Matchers.containsString("已保存创作配方")));
        var transcript = mvc.perform(get("/api/agent/conversations/" + conversation).with(user(owner)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        var saved = json.readTree(transcript).path("messages").get(0);
        assertThat(saved.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(saved.path("result").path("message").asText()).contains("已保存创作配方");
        assertThat(db.fetchCount(db.selectFrom("task"))).isEqualTo(2);
        var recipe = experience.recipes(owner.id()).getFirst();
        var version = recipe.versions().getFirst();
        var feedback = experience.creation(owner.id(), version.originId());
        assertThat(feedback.decision()).isEqualTo("ACCEPTED");
        assertThat(feedback.taskId()).isEqualTo(selectedTask);
        assertThat(version.slots()).containsExactly("lighting");

        mvc.perform(multipart("/api/agent/conversations/" + conversation + "/messages").with(user(owner)).with(csrf())
            .param("requestKey", UUID.randomUUID().toString()).param("instruction", "生成第1镜分镜图：lighting=冷白顶灯")
            .param("projectId", Long.toString(project)).param("episodeId", Long.toString(episode))
            .param("referenceKeys", "RECIPE:" + version.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.messages[1].execution.state").value("DONE"));
        long reuse = db.fetchOne("select id from task where type='IMAGE' and target_id=?", shot).get(0, Long.class);
        assertThat(snapshot(reuse).prompt()).contains("沈夜走进雨巷", "以 冷白顶灯 表现空间的明暗层次").doesNotContain("纸条落在地上");
        assertThat(snapshot(reuse).learning().recipe().versionId()).isEqualTo(version.id().toString());
    }

    @Test void selectedLegacyStoryboardImagesBecomeOneReusableRecipeWithoutNewGeneration() throws Exception {
        long third = shot(project, episode, 3, "冷色夜景里的旧行李箱");
        for (long target : List.of(shot, second, third, third)) {
            images.submitShot(owner.id(), target, UUID.randomUUID().toString());
            finish();
        }
        db.execute("update shot_image set task_id=null where episode_id=?", episode);
        assertThat(experience.context(owner.id(), TargetType.SHOT, third).examples()).isEmpty();
        var expected = db.fetch("select id::text from shot_image where episode_id=? and selected order by shot_id", episode).getValues(0, String.class);
        assertThat(expected).hasSize(3);
        String unselected = db.fetchOne("select id::text from shot_image where episode_id=? and not selected", episode).get(0, String.class);
        assertThatThrownBy(() -> experience.saveStoryboardRecipe(owner.id(), project, episode, UUID.randomUUID(),
            java.util.Set.of(expected.getFirst(), unselected), "过期选图", "冷光"))
            .isInstanceOf(ApiException.class).hasMessageContaining("不再是本集的选中图");

        var message = chat(UUID.randomUUID(), "我觉得这几张分镜图都挺好的啊，你帮我总结成创作配方吧").path("messages").get(0);
        assertThat(message.path("execution").path("state").asText()).isEqualTo("DONE");
        assertThat(message.path("result").path("message").asText()).contains("已保存创作配方");
        assertThat(message.path("result").path("details").get(0).asText()).contains("第 1、2、3 镜");
        assertThat(db.fetchCount(db.selectFrom("task"))).isEqualTo(4);
        assertThat(experience.recipes(owner.id())).hasSize(1);
        var recipe = experience.recipes(owner.id()).getFirst();
        var sources = json.readTree(db.fetchOne("select storyboard_sources from image_recipe_version where recipe_id=?", recipe.id()).get(0, String.class));
        assertThat(sources.valueStream().map(value -> value.path("imageId").asText()).toList()).containsExactlyElementsOf(expected);
        assertThat(experience.useRecipe(owner.id(), TargetType.SHOT, recipe.versions().getFirst().id(), Map.of("lighting", "冷色路灯")).rendered())
            .contains("冷色路灯");
        experience.saveRecipe(owner.id(), new SaveRecipe(UUID.randomUUID(), recipe.id(), 1, TargetType.SHOT, recipe.name(), "延续冷光风格", null));
        assertThat(db.fetchCount(db.selectFrom("image_recipe_version").where("recipe_id=? and jsonb_array_length(storyboard_sources)=3", recipe.id())))
            .isEqualTo(2);
    }

    @Test void ordinaryCandidateCannotBeSavedWithoutSatisfactionOrAcrossEpisodes() throws Exception {
        String task = images.submitShot(owner.id(), second, null).taskId();
        finish();
        doAnswer(call -> reply("save_image_recipe", Map.of("taskId", task, "name", "楼道光影", "template", "均匀冷光")))
            .when(model).complete(anyString(), any());
        var beforeAcceptance = chat(UUID.randomUUID(), "保存第2镜为配方《楼道光影》").path("messages").get(0);
        assertThat(beforeAcceptance.path("execution").path("trace").get(0).path("message").asText()).contains("确认满意");

        long foreignEpisode = db.fetchOne("insert into episode(user_id,project_id,episode_index,title) values (?,?,2,'后续') returning id",
            owner.id(), project).get(0, Long.class);
        long foreignShot = shot(project, foreignEpisode, 2, "另一集的画面");
        String foreignTask = images.submitShot(owner.id(), foreignShot, null).taskId();
        finish();
        doAnswer(call -> reply("save_image_recipe", Map.of("taskId", foreignTask, "accept", true, "name", "楼道光影", "template", "均匀冷光")))
            .when(model).complete(anyString(), any());
        var rejected = chat(UUID.randomUUID(), "满意第2镜，把它保存成创作配方").path("messages").get(0);
        assertThat(rejected.path("execution").path("trace").get(0).path("message").asText()).contains("资源不存在");
        assertThat(experience.recipes(owner.id())).isEmpty();
        assertThat(db.fetchCount(db.selectFrom("image_creation"))).isZero();
    }

    private AgentLoopModel.Reply reply(String name, Map<String, ?> args) throws Exception {
        return new AgentLoopModel.Reply(json.valueToTree(Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of(
            "id", "test_" + UUID.randomUUID(), "type", "function", "function", Map.of("name", name, "arguments", json.writeValueAsString(args)))))), json.createObjectNode());
    }

    private Creation accepted() throws Exception {
        var made = create(shot, null, "面容自然，颜色柔和");
        finish();
        return experience.decide(owner.id(), made.id(), Decision.ACCEPTED);
    }

    private Creation create(long target, Long source, String instruction) {
        return creation.create(owner.id(), new ImageCreationService.Request(UUID.randomUUID(), TargetType.SHOT, target, source, instruction, null, Map.of()));
    }

    private com.vibestory.provider.ImageProvider.Input snapshot(long task) {
        return images.input(db.fetchOne("select input_snapshot from task where id=?", task).get(0, String.class));
    }

    private void finish() throws Exception {
        var lease = store.claim("image-experience-test").orElseThrow();
        assertThat(store.succeedImage(lease, lease.version(), mock.generate(images.input(lease.input()), lease.signature()))).isTrue();
    }

    private JsonNode chat(UUID conversation, String instruction) throws Exception {
        var response = mvc.perform(multipart("/api/agent/conversations/" + conversation + "/messages").with(user(owner)).with(csrf())
            .param("requestKey", UUID.randomUUID().toString()).param("instruction", instruction)
            .param("projectId", Long.toString(project)).param("episodeId", Long.toString(episode))).andExpect(status().isOk()).andReturn();
        return json.readTree(response.getResponse().getContentAsByteArray());
    }

    private Viewer account(String email) {
        long id = db.fetchOne("insert into app_user(email,password_hash) values (?,'test-hash') returning id", email).get(0, Long.class);
        return new Viewer(id, email, "test-hash");
    }

    private long project(String name) {
        return db.fetchOne("insert into project(user_id,name,visual_type) values (?,?,'realistic') returning id", owner.id(), name).get(0, Long.class);
    }

    private long episode(long project) {
        return db.fetchOne("insert into episode(user_id,project_id,episode_index,title) values (?,?,1,'测试') returning id", owner.id(), project).get(0, Long.class);
    }

    private long shot(long project, long episode, int seq, String description) {
        return db.fetchOne("insert into shot(user_id,project_id,episode_id,seq,status,description) values (?,?,?,?,'CONFIRMED',?) returning id",
            owner.id(), project, episode, seq, description).get(0, Long.class);
    }
}
