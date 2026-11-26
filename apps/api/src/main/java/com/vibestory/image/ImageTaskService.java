package com.vibestory.image;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibestory.asset.AssetService;
import com.vibestory.common.*;
import com.vibestory.experience.ImageExperience;
import com.vibestory.provider.*;
import com.vibestory.storage.LocalStorage;
import com.vibestory.style.ReferenceImage;
import com.vibestory.task.InputSignature;
import com.vibestory.task.TaskService;
import com.vibestory.style.VisualStyleService;
import java.util.*;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ImageTaskService {
    private final DSLContext db;
    private final ScopeGuard scope;
    private final AssetService assets;
    private final ImageProperties config;
    private final InputSignature signatures;
    private final ObjectMapper json;
    private final LocalStorage storage;
    private final VisualStyleService styles;
    private final ImageProviders providers;
    private final ImageExperience experience;
    public ImageTaskService(DSLContext db, ScopeGuard scope, AssetService assets, ImageProperties config,
                            InputSignature signatures, ObjectMapper json, LocalStorage storage, VisualStyleService styles, ImageProviders providers,
                            ImageExperience experience) {
        this.db=db; this.scope=scope; this.assets=assets; this.config=config; this.signatures=signatures; this.json=json; this.storage=storage;
        this.styles=styles;
        this.providers=providers;
        this.experience=experience;
    }

    @Transactional
    public TaskService.Submission submitShot(long userId, long shotId, String nonce) {
        return submitBatchMember(userId,shotId,nonce,false);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public TaskService.Submission submitBatchMember(long userId,long shotId,String nonce,boolean rejectConflictingActive) {
        var shot = scope.shot(userId, shotId);
        return submit(userId, shot.get("project_id", Long.class), shot.get("episode_id", Long.class),
            shotInput(shot, nonce), rejectConflictingActive);
    }

    private ImageProvider.Input shotInput(Record shot, String nonce) {
        return shotInput(shot, nonce, "", null, null);
    }

    private ImageProvider.Input shotInput(Record shot, String nonce, String instruction,
                                          ImageProvider.RecipeUse recipe, UUID feedback) {
        long shotId = shot.get("id", Long.class);
        var characters = new ArrayList<ImageProvider.AssetSnapshot>();
        var references = new ArrayList<ImageProvider.Reference>();
        ImageProvider.AssetSnapshot scene = new ImageProvider.AssetSnapshot(null, shot.get("scene_name", String.class), null, null);
        var refs = db.fetch("""
            select r.role, coalesce(c.id,s.id) as asset_id, coalesce(c.name,s.name) as name,
                coalesce(c.description,s.description) as description,
                v.id as version_id,v.label,v.storage_key,v.media_type
            from asset_ref r left join character_asset c on c.id=r.character_id
            left join scene_asset s on s.id=r.scene_id
            left join asset_version v on (v.character_id=r.character_id or v.scene_id=r.scene_id) and v.is_selected
            where r.shot_id=? order by r.role,r.id
            """, shotId);
        for (var row : refs) {
            var source = new ImageProvider.AssetSnapshot(row.get("asset_id", String.class), row.get("name", String.class), row.get("version_id", String.class), row.get("label", String.class));
            if (row.get("role", String.class).equals("CHARACTER")) characters.add(source); else scene=source;
            if (row.get("version_id") != null) references.add(reference(row));
        }
        // Legacy or unbound names remain visible without inventing a selected version.
        try {
            for (var name : json.readTree(shot.get("character_names", String.class)))
                if (characters.stream().noneMatch(c -> c.name().equals(name.asText())))
                    characters.add(new ImageProvider.AssetSnapshot(null, name.asText(), null, null));
        } catch (java.io.IOException error) { throw new IllegalStateException("镜头人物名称无效", error); }
        var sources = new ImageProvider.Sources(List.copyOf(characters), scene);
        String prompt = style(shot) + "\n生成单幅分镜画面，保持人物外貌、服装与场景设定一致。\n画面："
            + shot.get("description", String.class) + "\n景别：" + shot.get("shot_size", String.class)
            + "；运镜：" + shot.get("camera_move", String.class)
            + "；场景：" + scene.name() + "；人物：" + String.join("、", characters.stream().map(ImageProvider.AssetSnapshot::name).toList());
        // Use the same selection as the frozen guidance; a name alone cannot bind a face to its role.
        int characterReference = 0;
        for (var ref : usedReferences(references)) {
            var source = ref.role().equals("CHARACTER")
                ? characters.stream().filter(c -> ref.versionId().equals(c.versionId())).findFirst().orElseThrow() : scene;
            prompt += "\n" + (ref.role().equals("CHARACTER") ? "人物参考图" + (++characterReference) : "场景参考图")
                + "对应「" + source.name() + "」，保持其视觉设定。"
                + (ref.role().equals("CHARACTER") ? "不将其身份套用给其他人物。" : "");
        }
        String current = instruction.isBlank() ? "" : "\n本轮用户要求：" + instruction;
        var learning = experience.freeze(shot.get("user_id", Long.class), shot.get("project_id", Long.class),
            ImageExperience.TargetType.SHOT, shotId, prompt + current, recipe, null, feedback);
        String reserved = experience.render(current, learning);
        prompt = appendAssetDescriptions(prompt, refs, reserved.codePointCount(0, reserved.length())) + current;
        return renderLearning(input("IMAGE", shotId, "SHOT", prompt, "16:9", sources, references, nonce), prompt, learning);
    }

    private String appendAssetDescriptions(String prompt, List<? extends Record> refs, int reserved) {
        var described = refs.stream().filter(row -> !Objects.toString(row.get("description"), "").isBlank()).toList();
        // Extra asset context must not make a previously valid shot exceed the provider's prompt limit.
        int remaining = Math.min(24000, providers.capabilities(config.provider()).maxPromptCharacters())
            - prompt.codePointCount(0, prompt.length()) - reserved;
        for (int index = 0; index < described.size(); index++) {
            var row = described.get(index);
            String label = "\n" + ("CHARACTER".equals(row.get("role")) ? "人物设定「" : "场景设定「") + row.get("name") + "」：";
            int labelLength = label.codePointCount(0, label.length());
            int budget = Math.min(400, remaining / (described.size() - index) - labelLength);
            if (budget < 1) continue;
            String description = row.get("description", String.class).strip();
            if (description.codePointCount(0, description.length()) > budget)
                description = description.substring(0, description.offsetByCodePoints(0, budget - 1)) + "…";
            prompt += label + description;
            remaining -= labelLength + description.codePointCount(0, description.length());
        }
        return prompt;
    }

    @Transactional
    public TaskService.Submission submitAsset(long userId, boolean character, long id, String nonce) {
        var asset = assets.lock(userId, character, id);
        return submit(userId, asset.get("project_id", Long.class), null, assetInput(asset, character, nonce));
    }

    public enum AssetType { ALL, CHARACTER, SCENE }
    public enum AssetSubmissionState { SUBMITTED, EXISTING_IMAGE, ACTIVE, BLOCKED, FAILED }
    public record AssetSubmission(AssetType type, String name, AssetSubmissionState state, String taskId, String reason) {}

    @Transactional
    public List<AssetSubmission> submitMissingAssetImages(long user, long project, AssetType type, Set<String> referencedAssets) {
        scope.lockProject(user, project);
        scope.personalProject(user, project);
        var results = new ArrayList<AssetSubmission>();
        for (var targetType : List.of(AssetType.CHARACTER, AssetType.SCENE)) {
            if (type != AssetType.ALL && type != targetType) continue;
            boolean character = targetType == AssetType.CHARACTER;
            for (var card : assets.list(user, project, character)) {
                if (referencedAssets.isEmpty() || referencedAssets.contains(targetType.name() + ":" + card.id()))
                    results.add(submitMissingAssetImage(user, targetType, card));
            }
        }
        return List.copyOf(results);
    }

    private AssetSubmission submitMissingAssetImage(long user, AssetType type, AssetService.Card card) {
        if (!card.versions().isEmpty())
            return new AssetSubmission(type, card.name(), AssetSubmissionState.EXISTING_IMAGE, null, "已有参考图");
        switch (card.generationState()) {
            case "queued", "running":
                return new AssetSubmission(type, card.name(), AssetSubmissionState.ACTIVE, card.taskId(), "已有生成任务");
            case "unknown":
                return new AssetSubmission(type, card.name(), AssetSubmissionState.BLOCKED, card.taskId(), "原生成结果未知，请先确认原任务");
            case "failed":
                return new AssetSubmission(type, card.name(), AssetSubmissionState.BLOCKED, card.taskId(), "原生成未成功，请在素材卡片处理原任务");
            default:
                try {
                    var task = submitAsset(user, type == AssetType.CHARACTER, Long.parseLong(card.id()), null);
                    return new AssetSubmission(type, card.name(), AssetSubmissionState.SUBMITTED, task.taskId(), "已提交生成");
                } catch (ApiException error) {
                    // Expected validation failures happen before the task insert and leave other submissions intact.
                    return new AssetSubmission(type, card.name(), AssetSubmissionState.FAILED, null, error.getMessage());
                }
        }
    }

    private ImageProvider.Input assetInput(Record asset, boolean character, String nonce) {
        long id = asset.get("id", Long.class);
        var selected = db.fetchOne("select id as version_id,storage_key,media_type from asset_version where " + (character ? "character_id" : "scene_id") + "=? and is_selected", id);
        var references = selected == null ? List.<ImageProvider.Reference>of() : List.of(new ImageProvider.Reference(selected.get("version_id", String.class), character ? "CHARACTER" : "SCENE", selected.get("storage_key", String.class), selected.get("media_type", String.class)));
        String prompt = style(asset) + "\n" + (character ? "人物设定，单人清晰正面形象：" : "场景设定，清晰环境全景：") + asset.get("name", String.class) + "。" + asset.get("description", String.class);
        return applyLearning(asset.get("user_id", Long.class), asset.get("project_id", Long.class),
            input("ASSET_IMAGE", id, character ? "CHARACTER" : "SCENE", prompt, character ? "1:1" : "16:9", null, references, nonce),
            prompt, null, null, null);
    }

    @Transactional
    public TaskService.Submission submitCreative(long user, ImageExperience.TargetType type, long target, Long sourceTask,
                                                String instruction, ImageProvider.RecipeUse recipe, UUID feedback, String nonce,
                                                ReferenceImage.Encoded uploadedReference) {
        var row = experience.target(user, type, target);
        long project = row.get("project_id", Long.class);
        var current = type == ImageExperience.TargetType.SHOT ? scope.shot(user, target)
            : assets.lock(user, type == ImageExperience.TargetType.CHARACTER, target);
        if (sourceTask == null && type == ImageExperience.TargetType.SHOT && uploadedReference == null)
            return submit(user, project, current.get("episode_id", Long.class), shotInput(current, nonce, instruction, recipe, feedback));
        ImageProvider.Input base;
        if (sourceTask == null) {
            base = type == ImageExperience.TargetType.SHOT
                ? shotInput(current, nonce)
                : assetInput(current, type == ImageExperience.TargetType.CHARACTER, nonce);
        } else {
            var source = db.fetchOne("""
                select input_snapshot from task where id=? and user_id=? and project_id=? and target_type=? and target_id=?
                and type in ('IMAGE','ASSET_IMAGE') and status='SUCCEEDED' and output_snapshot is not null
                """, sourceTask, user, project, type.name(), target);
            if (source == null) throw ApiException.conflict("请使用当前素材已完成的生成结果发起纠正");
            base = input(source.get(0, String.class));
            if (recipe == null && base.learning() != null) recipe = base.learning().recipe();
        }
        String prompt = base.learning() == null ? base.prompt() : base.learning().basePrompt();
        if (!instruction.isBlank()) prompt += "\n本轮用户要求：" + instruction;
        var references = base.references();
        if (uploadedReference != null) {
            references = List.of(assets.saveGenerationReference(user, project, type == ImageExperience.TargetType.CHARACTER, target, uploadedReference));
        } else if (sourceTask != null && type != ImageExperience.TargetType.SHOT) {
            // A new generation can reuse the prompt, but only a retry reuses a one-off upload.
            references = references.stream().filter(ref -> !db.fetchExists(db.selectOne().from("asset_version")
                .where("id=? and user_id=? and project_id=? and not visible_in_library", Long.parseLong(ref.versionId()), user, project))).toList();
        }
        var prepared = input(base.type(), target, type.name(), prompt, base.aspectRatio(), base.sources(), references, nonce);
        var guided = applyLearning(user, project, prepared, prompt, recipe, Objects.toString(sourceTask, null), feedback);
        Long episode = type == ImageExperience.TargetType.SHOT ? current.get("episode_id", Long.class) : null;
        return submit(user, project, episode, guided);
    }

    private ImageProvider.Input applyLearning(long user, long project, ImageProvider.Input input, String base,
                                              ImageProvider.RecipeUse recipe, String source, UUID feedback) {
        var learning = experience.freeze(user, project, ImageExperience.TargetType.valueOf(input.targetType()), input.targetId(), base, recipe, source, feedback);
        return renderLearning(input, base, learning);
    }

    private ImageProvider.Input renderLearning(ImageProvider.Input input, String base, ImageProvider.Learning learning) {
        if (learning == null) return input;
        learning = new ImageProvider.Learning(base, learning.preferences(), learning.recipe(), learning.sourceTaskId(), learning.feedbackId());
        String prompt = experience.render(base, learning);
        validatePrompt(prompt);
        return new ImageProvider.Input(input.type(), input.targetId(), input.targetType(), input.provider(), input.endpoint(), input.model(), prompt,
            input.aspectRatio(), input.promptVersion(), input.sources(), input.references(), input.guidance(), input.regenerateNonce(), learning);
    }

    private ImageProvider.Input input(String type, long id, String target, String prompt, String aspect, ImageProvider.Sources sources,
                                       List<ImageProvider.Reference> available, String nonce) {
        if (nonce != null && (nonce.isBlank() || nonce.length() > 128)) throw ApiException.badRequest("重新生成标识无效");
        validatePrompt(prompt);
        var used = usedReferences(available);
        String mode = available.isEmpty() ? "none" : used.isEmpty() ? "text-only" : used.size() == available.size() ? "full" : "partial";
        String notice = config.provider().equals("mock") ? "Mock 占位图，未验证视觉一致性"
            : mode.equals("text-only") ? "当前适配器仅使用文本提示，未发送资产参考图"
            : mode.equals("partial") ? "当前 MiniMax 接入仅发送一张人物参考图；其余图片未发送，人物与场景依提示词生成"
            : null;
        return new ImageProvider.Input(type, id, target, config.provider(), config.baseUrl(), config.model(), prompt,
            aspect, "image-v2", sources,
            List.copyOf(available), new ImageProvider.Guidance(mode, used.stream().map(ImageProvider.Reference::versionId).toList(), notice), nonce);
    }

    private List<ImageProvider.Reference> usedReferences(List<ImageProvider.Reference> available) {
        var capability = providers.capabilities(config.provider());
        var used = new ArrayList<ImageProvider.Reference>();
        used.addAll(available.stream().filter(r -> r.role().equals("CHARACTER")).limit(capability.characterReferences()).toList());
        if (capability.sceneReferences()) used.addAll(available.stream().filter(r -> r.role().equals("SCENE")).toList());
        return used;
    }

    private void validatePrompt(String prompt) {
        TextInput.validate(prompt, 24000, "图片提示词");
        if (prompt.codePointCount(0, prompt.length()) > providers.capabilities(config.provider()).maxPromptCharacters())
            throw ApiException.badRequest("图片提示词含偏好、配方和引用信息后过长，请缩短要求或停用部分偏好");
    }

    private String style(Record row) {
        var preset=styles.resolve(row.get("user_id",Long.class), row.get("visual_type",String.class));
        return "画面风格：" + preset.label() + "。" + preset.hint() + "。"
            + ("anime".equals(preset.id()) ? "二维赛璐璐动画，保持动画人物造型，不使用真人摄影风格。" : "")
            + Objects.toString(row.get("style"), "");
    }
    private ImageProvider.Reference reference(Record row) {
        return new ImageProvider.Reference(row.get("version_id", String.class), row.get("role", String.class), row.get("storage_key", String.class), row.get("media_type", String.class));
    }

    private TaskService.Submission submit(long userId, long projectId, Long episodeId, ImageProvider.Input input) {
        return submit(userId, projectId, episodeId, input, false);
    }

    private TaskService.Submission submit(long userId,long projectId,Long episodeId,ImageProvider.Input input, boolean rejectConflictingActive) {
        var frozen = signatures.of(input);
        String signature = frozen.signature();
        if(rejectConflictingActive && db.fetchOne("select id from task where user_id=? and type=? and target_type=? and target_id=? and status in ('QUEUED','RUNNING') and input_signature<>? limit 1",userId,input.type(),input.targetType(),input.targetId(),signature)!=null)
            throw ApiException.conflict("同镜头已有不同输入的活跃图片任务");
        // Same submitted input cannot bypass UNKNOWN acknowledgement by clicking the regular submit button.
        var existing = db.fetchOne("select id,status from task where user_id=? and type=? and target_type=? and target_id=? and input_signature=? and status in ('QUEUED','RUNNING','UNKNOWN') order by id desc limit 1",
            userId, input.type(), input.targetType(), input.targetId(), signature);
        if (existing != null) {
            if (existing.get("status", String.class).equals("UNKNOWN")) throw ApiException.conflict("同一输入的外部结果未知，请在原任务明确确认重试");
            return new TaskService.Submission(existing.get("id", String.class));
        }
        var row = db.fetchOne("""
            insert into task(user_id,project_id,episode_id,type,target_type,target_id,provider,input_signature,input_snapshot)
            values (?,?,?,?,?,?,?,?,?::jsonb)
            on conflict (user_id,type,target_type,target_id,input_signature) where status in ('QUEUED','RUNNING')
            do update set input_signature=excluded.input_signature returning id
            """, userId, projectId, episodeId, input.type(), input.targetType(), input.targetId(), input.provider(), signature, frozen.json());
        return new TaskService.Submission(row.get("id", String.class));
    }

    public ImageProvider.Input input(String snapshot) {
        try { return json.readValue(snapshot, ImageProvider.Input.class); }
        catch (JsonProcessingException error) { throw new IllegalStateException("图片输入快照无效", error); }
    }

    @Transactional
    public void prepareRetry(long userId, Record task) {
        var input = input(task.get("input_snapshot", String.class));
        if (input.type().equals("IMAGE")) {
            scope.shot(userId, input.targetId());
        } else assets.lock(userId, input.targetType().equals("CHARACTER"), input.targetId());
    }

    @Transactional
    public void install(long userId, long projectId, Long episodeId, long taskId, int attempt, ImageProvider.Input input, ImageProvider.Result result) {
        String prefix = "u/" + userId + "/p/" + projectId + "/images/" + taskId + "/" + attempt;
        String key = prefix + "/image." + (result.mediaType().equals("image/png") ? "png" : "jpg");
        assets.putFile(prefix, key, result.bytes());
        if (input.type().equals("IMAGE")) {
            boolean first = db.fetchOne("select id from shot_image where shot_id=? and selected", input.targetId()) == null;
            long version = db.fetchOne("select coalesce(max(version),0)+1 from shot_image where shot_id=?", input.targetId()).get(0, Long.class);
            db.execute("""
                insert into shot_image(shot_id,episode_id,version,selected,storage_key,input_snapshot,label,task_id,media_type)
                values (?,?,?,?,?,?::jsonb,?,?,?)
                """, input.targetId(), episodeId, version, first, key, encode(input.sources()), "候选 " + version, taskId, result.mediaType());
        } else assets.addVersion(userId, projectId, input.targetType().equals("CHARACTER"), input.targetId(), "生成版本 " + taskId,
            "generated", key, result.mediaType(), taskId, input.learning() != null && input.learning().feedbackId() != null);
        db.execute("update task set output_snapshot=?::jsonb where id=?", encode(Map.of("ready", true, "guidance", input.guidance())), taskId);
    }

    @Transactional
    public void select(long userId, long shotId, long imageId) {
        scope.shot(userId, shotId);
        if (db.fetchOne("select id from shot_image where id=? and shot_id=? and status='READY' and deleted_at is null",
            imageId, shotId) == null) throw ApiException.notFound();
        db.execute("update shot_image set selected=false where shot_id=? and selected", shotId);
        db.execute("update shot_image set selected=true where id=?", imageId);
    }

    @Transactional(readOnly = true)
    public com.vibestory.style.VisualStyleService.Image image(long userId, long id) {
        var row = db.fetchOne("select i.* from shot_image i join shot s on s.id=i.shot_id join project p on p.id=s.project_id and p.user_id=s.user_id where i.id=? and s.user_id=? and i.status='READY'", id, userId);
        if (row == null || row.get("media_type") == null) throw ApiException.notFound();
        var resource = storage.resource(row.get("storage_key", String.class));
        if (!resource.isReadable()) throw ApiException.notFound();
        return new com.vibestory.style.VisualStyleService.Image(resource, row.get("media_type", String.class));
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (JsonProcessingException error) { throw new IllegalStateException(error); }
    }
}
