package com.vibestory.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibestory.admission.AdmissionProperties;
import com.vibestory.agent.CreativeSkill.AssetDraft;
import com.vibestory.agent.CreativeSkill.EpisodeDraft;
import com.vibestory.agent.CreativeSkill.Role;
import com.vibestory.agent.CreativeSkill.ScriptDraft;
import com.vibestory.asset.AssetService;
import com.vibestory.breakdown.BreakdownService;
import com.vibestory.common.ApiException;
import com.vibestory.common.ScopeGuard;
import com.vibestory.common.TextInput;
import com.vibestory.episode.EpisodeService;
import com.vibestory.provider.TextProvider;
import com.vibestory.shot.ShotService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CreativeWorkflows {
    public enum CreativeState { QUEUED, RUNNING, READY, APPLIED, FAILED, UNKNOWN }
    public enum SourceKind { MANUSCRIPT, IDEA }
    public record CreativeSource(String id, String name, int characters, SourceKind kind, String ideaText) {}
    public record CreativeTurn(UUID id, UUID sessionId, Role role, CreativeState state, String summary, String error,
                               UUID scriptId, UUID previousId, boolean current, List<String> appliedIds,
                               boolean planShots, Integer shotsPerEpisode) {}
    public record CreativeProject(CreativeSource source, CreativeTurn plan, String planPreviewText) {}
    public record CreativeEpisode(UUID mainSessionId, UUID scriptSessionId, UUID storyboardSessionId,
                                  CreativeTurn script, CreativeTurn storyboard) {}
    public record EpisodePreview(String title, String summary, Integer start, Integer end, String opening, String closing,
                                 String story) {}
    public record CreativePlanPreview(UUID id, List<EpisodePreview> episodes, List<AssetDraft> characters, List<AssetDraft> scenes,
                                      boolean planShots, Integer shotsPerEpisode) {}
    record PlanDraft(List<EpisodeDraft> episodes, List<AssetDraft> characters, List<AssetDraft> scenes) {}
    public record CreativeStoryboard(UUID id, List<TextProvider.ShotDraft> shots, int originalShotCount, boolean replacesMedia) {}
    record EpisodeContinuation(String episodeId, String title, CreativeTurn turn, String progress, boolean finished) {}

    private static final int EPISODE_LIMIT = 32_000;
    private final DSLContext db;
    private final ScopeGuard scope;
    private final ObjectMapper json;
    private final CreativeModel model;
    private final AdmissionProperties admission;
    private final EpisodeService episodes;
    private final ShotService shots;
    private final AssetService assets;
    private final BreakdownService breakdowns;

    CreativeWorkflows(DSLContext db, ScopeGuard scope, ObjectMapper json, CreativeModel model, AdmissionProperties admission,
                      EpisodeService episodes, ShotService shots, AssetService assets, BreakdownService breakdowns) {
        this.db = db;
        this.scope = scope;
        this.json = json;
        this.model = model;
        this.admission = admission;
        this.episodes = episodes;
        this.shots = shots;
        this.assets = assets;
        this.breakdowns = breakdowns;
    }

    @Transactional
    public CreativeSource upload(long user, long project, UUID key, String name, String body, SourceKind kind) {
        lockProject(user, project);
        if (kind == null) kind = SourceKind.MANUSCRIPT;
        name = TextInput.name(name, "来源名称");
        TextInput.validate(body, 1024 * 1024, "项目原文");
        if (kind == SourceKind.IDEA) {
            if (body.strip().length() < 10 || body.length() > 3000)
                throw ApiException.badRequest("故事想法须为 10 至 3000 字符");
        } else if (body.strip().length() < 20) throw ApiException.badRequest("剧本至少需要 20 字符");
        var previous = db.fetchOne("select * from creative_source where project_id=? and request_key=?", project, key);
        if (previous != null) {
            if (!name.equals(previous.get("name", String.class)) || !body.equals(previous.get("body", String.class))
                || !kind.name().equals(previous.get("kind", String.class)))
                throw ApiException.conflict("同一上传标识不能用于不同原文");
            return source(previous);
        }
        return source(db.fetchOne("insert into creative_source(project_id,request_key,name,body,kind) values (?,?,?,?,?) returning *",
            project, key, name, body, kind.name()));
    }

    @Transactional(readOnly = true)
    public CreativeProject project(long user, long project) {
        return project(user, project, false);
    }

    @Transactional(readOnly = true)
    public CreativeProject project(long user, long project, boolean includePageContent) {
        scope.personalProject(user, project);
        var source = db.fetchOne("""
            select id,name,kind,char_length(body) as characters,case when ? and kind='IDEA' then body end as idea_text
            from creative_source where project_id=? order by id desc limit 1
            """, includePageContent, project);
        var session = sessionId(project, null, Role.PLAN);
        var plan = latest(session, includePageContent);
        boolean current = plan != null && source != null && sameLong(plan, "source_id", source, "id");
        String preview = includePageContent && current && state(plan) == CreativeState.RUNNING
            ? plan.get("plan_preview_text", String.class) : null;
        return new CreativeProject(source == null ? null : new CreativeSource(source.get("id", String.class), source.get("name", String.class),
                source.get("characters", Integer.class), SourceKind.valueOf(source.get("kind", String.class)), source.get("idea_text", String.class)),
            plan == null ? null : turn(plan, Role.PLAN, current), preview);
    }

    @Transactional
    public CreativeTurn startIdea(long user, long project, UUID key, String idea) {
        return startIdea(user, project, key, idea, null, null);
    }

    @Transactional
    public CreativeTurn startIdea(long user, long project, UUID key, String idea, Boolean planShots, Integer shotsPerEpisode) {
        lockProject(user, project);
        var existing = latestSource(project);
        boolean replay = existing != null && key.equals(existing.get("request_key", UUID.class));
        if (!replay && (existing != null || db.fetchExists(db.selectOne().from("episode").where("project_id=?", project))))
            throw ApiException.conflict("项目已有故事来源或分集，请先查看项目进度");
        upload(user, project, key, "故事想法", idea.length() < 10 ? "短剧创作想法：" + idea : idea, SourceKind.IDEA);
        return plan(user, project, key, "", planShots, shotsPerEpisode);
    }

    @Transactional
    public CreativeTurn plan(long user, long project, UUID key, String instruction) {
        return plan(user, project, key, instruction, null, null);
    }

    @Transactional
    public CreativeTurn plan(long user, long project, UUID key, String instruction, Boolean planShots, Integer shotsPerEpisode) {
        lockProject(user, project);
        var session = ensureSession(project, null, Role.PLAN, null);
        var old = replay(session, key, instruction, null);
        var source = old == null ? latestSource(project)
            : db.fetchOne("select * from creative_source where project_id=? and id=?", project, old.get("source_id"));
        if (source == null) throw ApiException.conflict("请先在项目概览导入剧本或输入故事想法");
        var previous = old == null ? latest(session) : old;
        var previousRequest = previous != null && sameLong(previous, "source_id", source, "id")
            ? new PlanBreakdownRequest(Boolean.TRUE.equals(previous.get("plan_shots", Boolean.class)),
                previous.get("requested_shot_count", Integer.class)) : null;
        var followOn = PlanBreakdownRequest.resolve(source.get("body", String.class), instruction, planShots, shotsPerEpisode, previousRequest);
        if (old != null) {
            if (followOn.enabled() != Boolean.TRUE.equals(old.get("plan_shots", Boolean.class))
                || !Objects.equals(followOn.shotsPerEpisode(), old.get("requested_shot_count", Integer.class)))
                throw ApiException.conflict("同一请求标识不能修改分镜规划要求");
            return turn(old, Role.PLAN, sameSource(project, old));
        }
        if (db.fetchExists(db.selectOne().from("creative_turn").where("session_id=? and source_id=? and state='APPLIED'", session, source.get("id"))))
            throw ApiException.conflict("该来源已创建分集");
        var created = enqueue(session, key, instruction, source.get("id", Long.class), null, null, null, null, null);
        return turn(db.fetchOne("update creative_turn set plan_shots=?, requested_shot_count=? where id=? returning *",
            followOn.enabled(), followOn.shotsPerEpisode(), created.get("id")), Role.PLAN, true);
    }

    @Transactional(readOnly = true)
    public CreativePlanPreview planPreview(long user, long project, UUID id) {
        scope.personalProject(user, project);
        var row = requireTurn(project, null, Role.PLAN, id);
        requireResult(row);
        var body = db.fetchOne("select body from creative_source where id=? and project_id=?", row.get("source_id"), project).get(0, String.class);
        var plan = drafts(row);
        return new CreativePlanPreview(id, plan.episodes().stream().map(draft -> {
            if (draft.story() != null)
                return new EpisodePreview(draft.title(), draft.summary(), null, null, null, null, draft.story());
            String part = body.substring(draft.start(), draft.end()).strip();
            int size = part.codePointCount(0, part.length());
            return new EpisodePreview(draft.title(), draft.summary(), draft.start(), draft.end(), CreativeSkill.clip(part, 100),
                part.substring(part.offsetByCodePoints(0, Math.max(0, size - 100))), null);
        }).toList(), plan.characters(), plan.scenes(), Boolean.TRUE.equals(row.get("plan_shots", Boolean.class)),
            row.get("requested_shot_count", Integer.class));
    }

    @Transactional
    public CreativeTurn acceptPlan(long user, long project, UUID id) {
        lockProject(user, project);
        var row = requireTurn(project, null, Role.PLAN, id);
        if (state(row) == CreativeState.APPLIED) return turn(row, Role.PLAN, sameSource(project, row));
        requireResult(row);
        var source = latestSource(project);
        if (source == null || !sameLong(row, "source_id", source, "id") || !latestId(row))
            throw ApiException.conflict("来源或分集草案已更新，请审阅最新版本");
        long sourceId = source.get("id", Long.class);
        String body = source.get("body", String.class);
        var ids = new ArrayList<Long>();
        var plan = drafts(row);
        for (var draft : plan.episodes()) {
            var created = episodes.create(user, project, draft.title());
            long episode = Long.parseLong(created.id());
            episodes.update(user, episode, null, draft.summary(), null);
            episodes.story(user, episode, draft.story() == null ? body.substring(draft.start(), draft.end()) : draft.story());
            db.execute("insert into creative_episode_source values (?,?,?,?,?)", episode, sourceId, id, draft.start(), draft.end());
            ids.add(episode);
        }
        assets.addPlanned(user, project, true, plan.characters());
        assets.addPlanned(user, project, false, plan.scenes());
        if (Boolean.TRUE.equals(row.get("plan_shots", Boolean.class))) {
            Integer count = row.get("requested_shot_count", Integer.class);
            for (long episode : ids) breakdowns.submit(user, episode, false, count);
            db.execute("update creative_turn set summary=? where id=?", "已创建 " + ids.size() + " 集，并提交"
                + (count == null ? "各集分镜拆解" : "每集 " + count + " 个分镜的拆解") + "，可在各集查看进度", id);
        }
        return turn(applied(id, ids), Role.PLAN, true);
    }

    @Transactional
    public CreativeEpisode episode(long user, long episode) {
        var row = lockEpisode(user, episode, null);
        long project = row.get("project_id", Long.class);
        UUID main = mainSession(user, project, episode);
        UUID script = ensureSession(project, episode, Role.SCRIPT, main);
        UUID board = ensureSession(project, episode, Role.STORYBOARD, main);
        return episodeView(row, main, script, board);
    }

    // Used by the main Agent. This projection contains summaries and references only.
    @Transactional(readOnly = true)
    public CreativeEpisode episodeSummary(long user, long episode, Long requestedProject) {
        scope.personalEpisode(user, episode);
        var row = db.fetchOne("select id,project_id,story_revision,shot_revision from episode where id=? and user_id=?", episode, user);
        if (row == null || requestedProject != null && !requestedProject.equals(row.get("project_id", Long.class)))
            throw ApiException.notFound();
        long project = row.get("project_id", Long.class);
        return episodeView(row, sessionId(project, episode, Role.MAIN), sessionId(project, episode, Role.SCRIPT),
            sessionId(project, episode, Role.STORYBOARD));
    }

    @Transactional
    public CreativeTurn script(long user, long episode, Long requestedProject, UUID key, String instruction) {
        var row = lockEpisode(user, episode, requestedProject);
        long project = row.get("project_id", Long.class);
        UUID session = childSession(user, project, episode, Role.SCRIPT);
        var old = replay(session, key, instruction, null);
        if (old != null) return turn(old, Role.SCRIPT, sameLong(old, "story_revision", row, "story_revision"));
        var body = row.get("story_content", String.class);
        if (body.strip().length() < 20 || body.length() > EPISODE_LIMIT)
            throw ApiException.badRequest("本集正文须为 20 至 32000 字符，长稿请先在项目概览分集");
        var previous = latestReady(session);
        UUID previousId = previous != null && sameLong(previous, "story_revision", row, "story_revision")
            ? previous.get("id", UUID.class) : null;
        return turn(enqueue(session, key, instruction, null, null, previousId, row.get("story_revision", Long.class), null, body),
            Role.SCRIPT, true);
    }

    @Transactional
    CreativeTurn originalScript(long user, long project, long episode, UUID key, String instruction, String brief) {
        var target = lockEpisode(user, episode, project);
        UUID session = childSession(user, project, episode, Role.SCRIPT);
        var previous = replay(session, key, instruction, null);
        if (previous != null) {
            if (!Boolean.TRUE.equals(previous.get("original_script")) || !brief.equals(previous.get("body")))
                throw ApiException.conflict("同一请求标识不能用于不同创作设定");
            return turn(previous, Role.SCRIPT, sameLong(previous, "story_revision", target, "story_revision"));
        }
        if (!target.get("story_content", String.class).isBlank())
            throw ApiException.conflict("本集已有正文，可先整理成待审稿");
        TextInput.validate(brief, 16_000, "创作设定");
        var draft = enqueue(session, key, instruction, null, null, null, target.get("story_revision", Long.class), null, brief);
        db.execute("update creative_turn set original_script=true where id=?", draft.get("id"));
        return turn(draft, Role.SCRIPT, true);
    }

    @Transactional
    void saveScriptDraft(long user, long project, long episode, UUID draftId, Long expectedRevision) {
        var target = lockEpisode(user, episode, project);
        var draft = requireTurn(project, episode, Role.SCRIPT, draftId);
        requireResult(draft);
        if (!sameLong(draft, "story_revision", target, "story_revision"))
            throw ApiException.conflict("正文已变化，请先核对当前正文与剧本草案");
        String script = decode(draft.get("result", String.class), ScriptDraft.class).script();
        saveScriptText(user, episode, target, script, expectedRevision);
    }

    @Transactional
    void saveReplyScript(long user, long project, long episode, String script, Long expectedRevision) {
        saveScriptText(user, episode, lockEpisode(user, episode, project), script, expectedRevision);
    }

    private void saveScriptText(long user, long episode, Record target, String script, Long expectedRevision) {
        validateScript(script);
        if (script.equals(target.get("story_content", String.class))) return;
        if (!target.get("story_content", String.class).isBlank() && expectedRevision == null)
            throw ApiException.conflict("本集已有正文，请先读取正文版本，并确认要替换的内容");
        episodes.story(user, episode, script, expectedRevision == null ? target.get("story_revision", Long.class) : expectedRevision);
    }

    @Transactional
    public CreativeTurn storyboard(long user, long episode, Long requestedProject, UUID key, UUID scriptId, String instruction) {
        return storyboard(user, episode, requestedProject, key, scriptId, instruction, null);
    }

    @Transactional
    public CreativeTurn storyboard(long user, long episode, Long requestedProject, UUID key, UUID scriptId, String instruction, Integer shotCount) {
        if (shotCount != null && (shotCount < 1 || shotCount > 300)) throw ApiException.badRequest("分镜数量须为 1 至 300");
        var row = lockEpisode(user, episode, requestedProject);
        long project = row.get("project_id", Long.class);
        UUID session = childSession(user, project, episode, Role.STORYBOARD);
        var old = replay(session, key, instruction, scriptId);
        if (old != null) {
            if (shotCount != null && !shotCount.equals(old.get("requested_shot_count", Integer.class)))
                throw ApiException.conflict("同一请求标识不能修改分镜数量");
            return turn(old, Role.STORYBOARD, boardCurrent(row, old, currentScript(row)));
        }
        var existingShots = savedShots(episode);
        var script = scriptId == null && !existingShots.isEmpty() ? null : currentScript(row);
        if (scriptId != null && (script == null || !scriptId.equals(script.get("id", UUID.class))))
            throw ApiException.conflict("指定的剧本草案已变化，请读取当前版本");
        scriptId = script == null ? null : script.get("id", UUID.class);
        String body = script == null ? row.get("story_content", String.class)
            : decode(db.fetchOne("select result from creative_turn where id=?", scriptId).get(0, String.class), ScriptDraft.class).script();
        if (body.isBlank()) throw ApiException.conflict("请先写入本集正文，再规划分镜");
        if (shotCount == null) shotCount = preferredShotCount(episode);
        var previous = latestReady(session);
        UUID previousId = previous != null && Objects.equals(scriptId, previous.get("script_id", UUID.class))
            && sameLong(previous, "story_revision", row, "story_revision") ? previous.get("id", UUID.class) : null;
        var draft = enqueue(session, key, instruction, null, scriptId, previousId,
            row.get("story_revision", Long.class), row.get("shot_revision", Long.class), null);
        var input = new java.util.LinkedHashMap<String, Object>();
        input.put("script", body); input.put("scriptId", scriptId); input.put("episodeId", episode);
        input.put("storyRevision", row.get("story_revision", Long.class)); input.put("shotRevision", row.get("shot_revision", Long.class));
        input.put("requestedShotCount", Objects.requireNonNullElse(shotCount, 0)); input.put("currentShots", existingShots);
        input.put("characters", db.fetch("select name from character_asset where project_id=? order by id limit 30", project).getValues("name", String.class));
        input.put("scenes", db.fetch("select name from scene_asset where project_id=? order by id limit 30", project).getValues("name", String.class));
        input.put("mediaState", storyboardMediaState(episode));
        return turn(db.fetchOne("update creative_turn set requested_shot_count=?,storyboard_input=?::jsonb where id=? returning *",
            shotCount, encode(input), draft.get("id")), Role.STORYBOARD, true);
    }

    @Transactional
    EpisodeContinuation continueEpisode(long user, long project, UUID run, Long currentEpisode, String title,
                                        boolean planShots, int shotCount, String instruction) {
        lockProject(user, project);
        var parent = db.fetchOne("""
            select continuation_episode_id from agent_run where id=? and user_id=? and project_id=? and role='MAIN'
            """, run, user, project);
        if (parent == null) throw ApiException.notFound();
        Long episode = parent.get(0, Long.class);
        if (episode == null) {
            Record current = currentEpisode == null ? null : lockEpisode(user, currentEpisode, project);
            if (current != null && (!current.get("story_content", String.class).isBlank()
                    || current.get("breakdown_task_id") != null
                    || db.fetchExists(db.selectOne().from("shot").where("episode_id=?", currentEpisode))))
                throw ApiException.conflict("本集已有正文或镜头，请选择空白分集续写");
            Integer currentIndex = current == null ? null : current.get("episode_index", Integer.class);
            var source = db.fetchOne("""
                select id,story_revision,story_content from episode where project_id=? and user_id=?
                and (cast(? as integer) is null or episode_index < cast(? as integer))
                order by episode_index desc limit 1
                """, project, user, currentIndex, currentIndex);
            if (source == null || source.get("story_content", String.class).strip().length() < 20)
                throw ApiException.conflict("上一集需要有至少 20 字的正文，才能续写新一集");
            var target = current == null ? episodes.create(user, project, title.isBlank() ? null : title) : episodes.get(user, currentEpisode);
            episode = Long.parseLong(target.id());
            db.execute("update agent_run set continuation_episode_id=? where id=?", episode, run);
            var session = childSession(user, project, episode, Role.SCRIPT);
            String body = source.get("story_content", String.class);
            int size = body.codePointCount(0, body.length());
            String ending = body.substring(body.offsetByCodePoints(0, Math.max(0, size - EPISODE_LIMIT)));
            var draft = enqueue(session, run, instruction, null, null, null, target.storyRevision(), null, ending);
            db.execute("""
                update creative_turn set continuation_source_episode_id=?, continuation_source_revision=?, requested_shot_count=?
                where id=?
                """, source.get("id"), source.get("story_revision"), shotCount == 0 ? null : shotCount, draft.get("id"));
            return new EpisodeContinuation(target.id(), target.title(), turn(draft, Role.SCRIPT, true), "正在续写剧本", false);
        }

        var target = lockEpisode(user, episode, project);
        String episodeId = Long.toString(episode);
        String episodeTitle = target.get("title", String.class);
        var script = replay(sessionId(project, episode, Role.SCRIPT), run, instruction, null);
        if (script == null) throw ApiException.conflict("续写任务已移除，请检查分集");
        if (state(script) == CreativeState.QUEUED || state(script) == CreativeState.RUNNING)
            return new EpisodeContinuation(episodeId, episodeTitle, turn(script, Role.SCRIPT, true), "正在续写剧本", false);
        if (state(script) != CreativeState.READY)
            throw ApiException.conflict("剧本未完成：" + script.get("error", String.class));
        if (!planShots) return new EpisodeContinuation(episodeId, episodeTitle, turn(script, Role.SCRIPT,
            sameLong(script, "story_revision", target, "story_revision")), "已保存续写正文", true);

        UUID scriptId = script.get("id", UUID.class);
        var board = storyboard(user, episode, project, run, scriptId, instruction, script.get("requested_shot_count", Integer.class));
        if (board.state() == CreativeState.QUEUED || board.state() == CreativeState.RUNNING) {
            return new EpisodeContinuation(episodeId, episodeTitle, board, "剧本已保存，正在规划分镜", false);
        }
        if (board.state() == CreativeState.FAILED || board.state() == CreativeState.UNKNOWN)
            throw ApiException.conflict("分镜未完成：" + board.error());
        var applied = applyStoryboard(user, episode, project, board.id());
        return new EpisodeContinuation(episodeId, episodeTitle, applied, "已续写剧本并生成 " + applied.appliedIds().size() + " 个分镜",
            true);
    }

    @Transactional(readOnly = true)
    public ScriptDraft scriptPreview(long user, long episode, UUID id) {
        var row = episodeRow(user, episode, null);
        var script = requireTurn(row.get("project_id", Long.class), episode, Role.SCRIPT, id);
        requireResult(script);
        return decode(script.get("result", String.class), ScriptDraft.class);
    }

    @Transactional(readOnly = true)
    public CreativeStoryboard storyboardPreview(long user, long episode, UUID id) {
        var row = episodeRow(user, episode, null);
        var board = requireTurn(row.get("project_id", Long.class), episode, Role.STORYBOARD, id);
        requireResult(board);
        var input = storyboardInput(board);
        var media = input.path("mediaState");
        return new CreativeStoryboard(id, storyboardShots(board), input.path("currentShots").size(),
            media.path("images").size() > 0 || media.path("videos").size() > 0 || media.path("activeTasks").size() > 0);
    }

    @Transactional
    public CreativeTurn applyStoryboard(long user, long episode, Long requestedProject, UUID id) {
        var row = lockEpisode(user, episode, requestedProject);
        long project = row.get("project_id", Long.class);
        var board = requireTurn(project, episode, Role.STORYBOARD, id);
        if (state(board) == CreativeState.APPLIED) return turn(board, Role.STORYBOARD, boardCurrent(row, board, currentScript(row)));
        requireResult(board);
        if (!boardCurrent(row, board, currentScript(row)) || !latestId(board))
            throw ApiException.conflict("正文、镜头或脚本版本已变化，请重新规划分镜");
        if (db.fetchExists(db.selectOne().from("task").where("episode_id=? and type='BREAKDOWN' and status in ('QUEUED','RUNNING','UNKNOWN')", episode)))
            throw ApiException.conflict("本集还有未结束的拆镜任务，请处理后再应用草案");
        var input = storyboardInput(board);
        if (input.isObject()) {
            if (!input.path("mediaState").equals(json.valueToTree(storyboardMediaState(episode))))
                throw ApiException.conflict("分镜图片、视频或生成任务已变化，请重新规划后审阅");
        } else if (db.fetchExists(db.selectOne().from("shot").where("episode_id=?", episode)))
            throw ApiException.conflict("这份旧草案未记录现有分镜，请重新规划后审阅");
        new com.vibestory.provider.ShotDraftValidation().validateCount(storyboardShots(board), board.get("requested_shot_count", Integer.class));
        var ids = shots.replace(user, project, episode, storyboardShots(board));
        db.execute("""
            update episode set breakdown_state='DONE', breakdown_task_id=null, shot_revision=shot_revision+1, version=version+1,
                updated_at=clock_timestamp() where id=?
            """, episode);
        scope.touchProject(project, user);
        return turn(applied(id, ids), Role.STORYBOARD, true);
    }

    // Only the child tool set calls these methods. Identity comes from the run, never model arguments.
    Object childInput(long user, UUID id) {
        var turn = childTurn(user, id);
        if (turn.get("storyboard_input") != null) {
            var input = (com.fasterxml.jackson.databind.node.ObjectNode) storyboardInput(turn);
            input.remove("mediaState");
            return input;
        }
        if (Boolean.TRUE.equals(turn.get("original_script"))) return Map.of("brief", turn.get("body", String.class),
            "episodeNumber", episodeRow(user, turn.get("episode_id", Long.class), turn.get("project_id", Long.class))
                .get("episode_index", Integer.class));
        if (turn.get("continuation_source_episode_id") != null) return Map.of(
            "previousEpisode", turn.get("body", String.class),
            "previousEpisodeId", turn.get("continuation_source_episode_id", Long.class),
            "previousStoryRevision", turn.get("continuation_source_revision", Long.class),
            "episodeNumber", db.fetchOne("select episode_index from episode where id=?", turn.get("episode_id")).get(0, Integer.class));
        if (turn.get("body") != null) return java.util.Map.of("source", turn.get("body", String.class),
            "storyRevision", turn.get("story_revision", Long.class));
        var script = db.fetchOne("select result from creative_turn where id=? and state='READY'", turn.get("script_id"));
        if (script == null) throw ApiException.conflict("绑定的剧本不可读取");
        long project = turn.get("project_id", Long.class);
        return java.util.Map.of("script", decode(script.get(0, String.class), ScriptDraft.class).script(),
            "scriptId", turn.get("script_id", UUID.class), "episodeId", turn.get("episode_id", Long.class),
            "requestedShotCount", Objects.requireNonNullElse(turn.get("requested_shot_count", Integer.class), 0),
            "characters", db.fetch("select name from character_asset where project_id=? order by id limit 30", project).getValues("name", String.class),
            "scenes", db.fetch("select name from scene_asset where project_id=? order by id limit 30", project).getValues("name", String.class));
    }

    Object childPrevious(long user, UUID id) {
        var turn = childTurn(user, id);
        var currentShots = storyboardInput(turn).path("currentShots");
        if (currentShots.isArray() && !currentShots.isEmpty()) return Map.of("shots", currentShots, "source", "本轮开始时已保存的分镜");
        if (turn.get("previous_id") == null) return java.util.Map.of();
        var prior = db.fetchOne("select result from creative_turn where id=? and session_id=?", turn.get("previous_id"), turn.get("session_id"));
        return prior == null ? java.util.Map.of() : decode(prior.get(0, String.class), Object.class);
    }

    CreativeTurn publishDraft(long user, UUID id, UUID lease, com.fasterxml.jackson.databind.JsonNode draft) {
        var turn = childTurn(user, id);
        Object result;
        String summary;
        Long storyRevision = turn.get("story_revision", Long.class);
        Role role = Role.valueOf(turn.get("role", String.class));
        if (role == Role.SCRIPT) {
            if (!draft.path("script").isTextual() || !draft.path("summary").isTextual())
                throw ApiException.badRequest("script 和 summary 必须是字符串");
            var script = strictDraft(draft, ScriptDraft.class);
            validateScript(script.script());
            TextInput.validate(script.summary(), 800, "脚本摘要");
            result = script;
            summary = CreativeSkill.clip(script.summary(), 150);
            if (turn.get("continuation_source_episode_id") != null || Boolean.TRUE.equals(turn.get("original_script"))) {
                var savedEpisode = episodes.story(user, turn.get("episode_id", Long.class), script.script(), storyRevision);
                storyRevision = savedEpisode.storyRevision();
            }
        } else {
            if (!draft.isObject() || draft.size() != 1 || !draft.path("shots").isArray())
                throw ApiException.badRequest("draft 只包含 shots 镜头数组");
            for (int i = 0; i < draft.path("shots").size(); i++) {
                var shot = draft.path("shots").get(i);
                for (String field : List.of("description","dialogue","sceneName","shotSize","cameraMove"))
                    if (!shot.path(field).isTextual()) throw ApiException.badRequest("shots[" + i + "]." + field + " 必须是字符串");
                if (!shot.path("durationMs").isIntegralNumber() || !shot.path("characterNames").isArray())
                    throw ApiException.badRequest("shots[" + i + "] 的 durationMs 必须是整数，characterNames 必须是字符串数组");
                for (var name : shot.path("characterNames")) if (!name.isTextual())
                    throw ApiException.badRequest("shots[" + i + "].characterNames 只能包含字符串");
            }
            var board = java.util.Arrays.asList(strictDraft(draft.path("shots"), TextProvider.ShotDraft[].class));
            new com.vibestory.provider.ShotDraftValidation().validate(board);
            Integer requestedCount = turn.get("requested_shot_count", Integer.class);
            if (requestedCount != null && board.size() != requestedCount)
                throw ApiException.badRequest("本轮需要 " + requestedCount + " 个分镜，请调整数量后再提交");
            result = board.stream().map(TextProvider.ShotDraft::withDefaultDuration).toList();
            summary = "分镜草案包含 " + board.size() + " 镜，待审阅应用";
        }
        // A continuation saves the episode story and advances its draft revision in the same tool transaction.
        var saved = db.fetchOne("""
            update creative_turn set result=?::jsonb,summary=?,story_revision=?,state='READY',lease_id=null,lease_until=null
            where id=? and state='RUNNING' and lease_id=? and lease_until >= clock_timestamp() returning *
            """, encode(result), summary, storyRevision, id, lease);
        if (saved == null) throw ApiException.conflict("子任务执行租约已变化");
        return turn(saved, role, true);
    }

    private void validateScript(String script) {
        TextInput.validate(script, 128_000, "脚本");
        if (script.strip().length() < 20 || script.length() > EPISODE_LIMIT)
            throw ApiException.badRequest("剧本须为 20 至 32000 字符");
    }

    private Record childTurn(long user, UUID id) {
        var row = db.fetchOne("""
            select t.*,s.project_id,s.episode_id,s.role from creative_turn t
            join creative_session s on s.id=t.session_id join project p on p.id=s.project_id
            where t.id=? and p.user_id=? and s.role in ('SCRIPT','STORYBOARD')
            """, id, user);
        if (row == null) throw ApiException.notFound();
        scope.personalEpisode(user, row.get("episode_id", Long.class));
        return row;
    }

    private <T> T strictDraft(com.fasterxml.jackson.databind.JsonNode value, Class<T> type) {
        try {
            return json.readerFor(type).with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
                .without(com.fasterxml.jackson.databind.DeserializationFeature.ACCEPT_FLOAT_AS_INT).readValue(value);
        } catch (java.io.IOException invalid) { throw ApiException.badRequest("草稿字段不完整或包含未知字段，请按 Skill 的 JSON 结构修复"); }
    }

    private CreativeEpisode episodeView(Record episode, UUID main, UUID scriptSession, UUID boardSession) {
        var script = latest(scriptSession);
        var board = latest(boardSession);
        return new CreativeEpisode(main, scriptSession, boardSession,
            script == null ? null : turn(script, Role.SCRIPT, sameLong(script, "story_revision", episode, "story_revision")),
            board == null ? null : turn(board, Role.STORYBOARD, boardCurrent(episode, board, currentScript(episode))));
    }

    private Record currentScript(Record episode) {
        var script = latestReady(sessionId(episode.get("project_id", Long.class), episode.get("id", Long.class), Role.SCRIPT));
        return script != null && sameLong(script, "story_revision", episode, "story_revision") ? script : null;
    }

    private boolean boardCurrent(Record episode, Record board, Record script) {
        return (board.get("script_id") == null || script != null && script.get("id", UUID.class).equals(board.get("script_id", UUID.class)))
            && sameLong(board, "story_revision", episode, "story_revision")
            && episode.get("shot_revision", Long.class) == board.get("shot_revision", Long.class) + (state(board) == CreativeState.APPLIED ? 1 : 0);
    }

    Map<String, Object> storyboardRequirements(long user, long episode) {
        scope.personalEpisode(user, episode);
        Integer count = preferredShotCount(episode);
        return count == null ? Map.of() : Map.of("requestedShotCount", count);
    }

    private Integer preferredShotCount(long episode) {
        var prior = db.fetchOne("""
            select t.requested_shot_count from creative_turn t join creative_session s on s.id=t.session_id
            where s.episode_id=? and s.role='STORYBOARD' and t.requested_shot_count is not null
                and t.state in ('QUEUED','RUNNING','READY','APPLIED') order by t.seq desc limit 1
            """, episode);
        if (prior != null) return prior.get(0, Integer.class);
        var plan = db.fetchOne("""
            select t.requested_shot_count,t.instruction,s.body from creative_episode_source e
            join creative_turn t on t.id=e.draft_id join creative_source s on s.id=e.source_id where e.episode_id=?
            """, episode);
        if (plan == null) return null;
        if (plan.get("requested_shot_count") != null) return plan.get("requested_shot_count", Integer.class);
        // Legacy plans retained the user's count only in their frozen source / planning notes.
        try { return PlanBreakdownRequest.resolve(plan.get("body", String.class), plan.get("instruction", String.class), null, null).shotsPerEpisode(); }
        catch (ApiException invalidLegacyCount) { return null; }
    }

    private List<Map<String, Object>> savedShots(long episode) {
        return db.fetch("""
            select id,seq,description,dialogue,scene_name,shot_size,camera_move,duration_ms,character_names
            from shot where episode_id=? order by seq
            """, episode).stream().map(row -> {
                var item = new java.util.LinkedHashMap<String, Object>();
                item.put("id", row.get("id", String.class)); item.put("seq", row.get("seq", Integer.class));
                item.put("description", row.get("description", String.class)); item.put("dialogue", row.get("dialogue", String.class));
                item.put("sceneName", row.get("scene_name", String.class)); item.put("shotSize", row.get("shot_size", String.class));
                item.put("cameraMove", row.get("camera_move", String.class)); item.put("durationMs", row.get("duration_ms", Integer.class));
                item.put("characterNames", decode(row.get("character_names", String.class), String[].class));
                return (Map<String, Object>) item;
            }).toList();
    }

    private Map<String, Object> storyboardMediaState(long episode) {
        return Map.of("images", db.fetch("""
                select id::text,status,selected,(deleted_at is not null) as deleted,version::text
                from shot_image where episode_id=? order by id
                """, episode).intoMaps(),
            "videos", db.fetch("select id::text from video where episode_id=? order by id", episode).getValues(0, String.class),
            "activeTasks", db.fetch("""
                select id::text,status,version::text from task where episode_id=? and type in ('IMAGE','VIDEO')
                and status in ('QUEUED','RUNNING','UNKNOWN') order by id
                """, episode).intoMaps());
    }

    private com.fasterxml.jackson.databind.JsonNode storyboardInput(Record row) {
        String input = row.get("storyboard_input", String.class);
        return input == null ? json.nullNode() : decode(input, com.fasterxml.jackson.databind.JsonNode.class);
    }

    private boolean latestId(Record turn) {
        return turn.get("id", UUID.class).equals(latest(turn.get("session_id", UUID.class)).get("id", UUID.class));
    }

    private boolean sameSource(long project, Record turn) {
        var source = latestSource(project);
        return source != null && sameLong(turn, "source_id", source, "id");
    }

    private static boolean sameLong(Record a, String af, Record b, String bf) {
        return Objects.equals(a.get(af, Long.class), b.get(bf, Long.class));
    }

    private void lockProject(long user, long project) {
        scope.personalProject(user, project);
        scope.lockProject(user, project);
    }

    private Record lockEpisode(long user, long episode, Long project) {
        scope.personalEpisode(user, episode);
        scope.lockEpisode(user, episode);
        return episodeRow(user, episode, project);
    }

    private Record episodeRow(long user, long episode, Long project) {
        scope.personalEpisode(user, episode);
        var row = db.fetchOne("select * from episode where id=? and user_id=?", episode, user);
        if (row == null || project != null && !project.equals(row.get("project_id", Long.class))) throw ApiException.notFound();
        return row;
    }

    private UUID childSession(long user, long project, long episode, Role role) {
        return ensureSession(project, episode, role, mainSession(user, project, episode));
    }

    private UUID mainSession(long user, long project, long episode) {
        UUID main = ensureSession(project, episode, Role.MAIN, null);
        db.execute("""
            insert into agent_conversation(id,user_id,title,creative_episode_id)
            select ?,user_id,title || ' · 主会话',id from episode where id=? and user_id=?
            on conflict (id) do nothing
            """, main, episode, user);
        return main;
    }

    void requireConversationScope(UUID conversation, Long episode) {
        var row = db.fetchOne("select episode_id from creative_session where id=? and role='MAIN'", conversation);
        if (row != null && !Objects.equals(episode, row.get("episode_id", Long.class))) throw ApiException.notFound();
    }

    private UUID ensureSession(long project, Long episode, Role role, UUID parent) {
        db.execute("""
            insert into creative_session(id,project_id,episode_id,parent_id,role) values (?,?,?,?,?)
            on conflict (project_id,episode_id,role) do nothing
            """, UUID.randomUUID(), project, episode, parent, role.name());
        return sessionId(project, episode, role);
    }

    private UUID sessionId(long project, Long episode, Role role) {
        var row = db.fetchOne("select id from creative_session where project_id=? and episode_id is not distinct from cast(? as bigint) and role=?",
            project, episode, role.name());
        return row == null ? null : row.get("id", UUID.class);
    }

    private Record requireTurn(long project, Long episode, Role role, UUID id) {
        var row = db.fetchOne("select * from creative_turn where session_id=? and id=?", sessionId(project, episode, role), id);
        if (row == null) throw ApiException.notFound();
        return row;
    }

    private static final String TURN_FIELDS = """
        id,session_id,source_id,script_id,previous_id,story_revision,shot_revision,state,summary,error,applied_ids,plan_shots,requested_shot_count
        from creative_turn where session_id=?
        """;

    private Record latest(UUID session) {
        return latest(session, false);
    }

    private Record latest(UUID session, boolean includePlanPreview) {
        String columns = includePlanPreview ? "plan_preview_text, " : "";
        return session == null ? null : db.fetchOne("select " + columns + TURN_FIELDS + " order by seq desc limit 1", session);
    }

    private Record latestReady(UUID session) {
        return session == null ? null : db.fetchOne("select " + TURN_FIELDS + " and state in ('READY','APPLIED') order by seq desc limit 1", session);
    }

    private Record latestSource(long project) {
        return db.fetchOne("select * from creative_source where project_id=? order by id desc limit 1", project);
    }

    private Record replay(UUID session, UUID key, String instruction, UUID scriptId) {
        TextInput.validate(instruction, 2000, "创作要求");
        var row = db.fetchOne("select * from creative_turn where session_id=? and request_key=?", session, key);
        if (row != null && (!instruction.equals(row.get("instruction", String.class)) ||
                scriptId != null && !scriptId.equals(row.get("script_id", UUID.class))))
            throw ApiException.conflict("同一请求标识不能用于不同指令或输入");
        return row;
    }

    private Record enqueue(UUID session, UUID key, String instruction, Long source, UUID script, UUID previous,
                           Long storyRevision, Long shotRevision, String body) {
        if (admission.enabled()) throw ApiException.conflict("共享文本准入开启时暂不能发起创作子会话");
        if (db.fetchExists(db.selectOne().from("creative_turn").where("session_id=? and state in ('QUEUED','RUNNING')", session)))
            throw ApiException.conflict("该子会话已有进行中的轮次");
        var config = model.configuration();
        return db.fetchOne("""
            insert into creative_turn(id,session_id,request_key,source_id,script_id,previous_id,story_revision,
                shot_revision,body,instruction,provider,endpoint,model,state)
            values (?,?,?,?,?,?,?,?,?,?,?,?,?,'QUEUED') returning *
            """, UUID.randomUUID(), session, key, source, script, previous, storyRevision, shotRevision, body, instruction,
            config.provider(), config.endpoint(), config.model());
    }

    private Record applied(UUID id, List<Long> ids) {
        return db.fetchOne("update creative_turn set state='APPLIED', applied_ids=cast(? as bigint[]) where id=? returning *",
            ids.toArray(Long[]::new), id);
    }

    private void requireResult(Record turn) {
        if (state(turn) != CreativeState.READY && state(turn) != CreativeState.APPLIED)
            throw ApiException.conflict("产物仍未完成，请查看创作进度");
    }

    private static CreativeState state(Record row) { return CreativeState.valueOf(row.get("state", String.class)); }

    private CreativeSource source(Record row) {
        String body = row.get("body", String.class);
        return new CreativeSource(row.get("id", String.class), row.get("name", String.class), body.codePointCount(0, body.length()),
            SourceKind.valueOf(row.get("kind", String.class)), null);
    }

    private CreativeTurn turn(Record row, Role role, boolean current) {
        var ids = row.get("applied_ids", Long[].class);
        return new CreativeTurn(row.get("id", UUID.class), row.get("session_id", UUID.class), role, state(row),
            row.get("summary", String.class), row.get("error", String.class), row.get("script_id", UUID.class),
            row.get("previous_id", UUID.class), current,
            ids == null ? List.of() : Arrays.stream(ids).map(String::valueOf).toList(),
            Boolean.TRUE.equals(row.get("plan_shots", Boolean.class)), role == Role.PLAN ? row.get("requested_shot_count", Integer.class) : null);
    }

    PlanDraft drafts(Record row) {
        String result = row.get("result", String.class);
        if (result == null) return new PlanDraft(List.of(), List.of(), List.of());
        // Earlier plans persisted only the array of manuscript ranges.
        if (result.stripLeading().startsWith("["))
            return new PlanDraft(Arrays.asList(decode(result, EpisodeDraft[].class)), List.of(), List.of());
        return decode(result, PlanDraft.class);
    }

    List<TextProvider.ShotDraft> storyboardShots(Record row) {
        return Arrays.asList(decode(row.get("result", String.class), TextProvider.ShotDraft[].class));
    }

    <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (JsonProcessingException error) { throw new IllegalStateException("创作产物无法读取", error); }
    }

    String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalStateException("创作产物无法保存", error); }
    }
}
