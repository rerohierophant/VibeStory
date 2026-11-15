package com.vibestory.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibestory.common.ApiException;
import com.vibestory.experience.ImageExperience.TargetType;
import java.util.List;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

@Component
class AgentReferences {
    static final String PROMPT_SEPARATOR = "\n\n本轮引用（JSON 数据）：\n";

    public enum Kind { CHARACTER, SCENE, RECIPE }

    public record Reference(Kind kind, String id, String name, Integer version, TargetType targetType, String description) {
        String key() { return kind.name() + ":" + id; }
    }

    private final DSLContext db;
    private final ObjectMapper json;

    AgentReferences(DSLContext db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    List<Reference> resolve(long user, Long project, List<String> keys) {
        if (keys == null || keys.isEmpty()) return List.of();
        if (keys.size() > 6 || keys.stream().distinct().count() != keys.size())
            throw ApiException.badRequest("每条消息最多引用 6 项，且不能重复引用");
        return keys.stream().map(key -> resolve(user, project, key)).toList();
    }

    private Reference resolve(long user, Long project, String key) {
        if (key == null || !key.matches("(?:CHARACTER|SCENE):[1-9][0-9]{0,18}|RECIPE:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw ApiException.badRequest("引用格式不正确");
        var parts = key.split(":", 2);
        var kind = Kind.valueOf(parts[0]);
        if (kind == Kind.RECIPE) {
            var row = db.fetchOne("""
                select r.name, r.target_type, v.number, v.template
                from image_recipe_version v join image_recipe r on r.id=v.recipe_id
                where v.id=? and v.user_id=? and r.user_id=?
                """, UUID.fromString(parts[1]), user, user);
            if (row == null) throw ApiException.notFound();
            return new Reference(kind, parts[1], row.get("name", String.class), row.get("number", Integer.class),
                TargetType.valueOf(row.get("target_type", String.class)), row.get("template", String.class));
        }
        if (project == null) throw ApiException.badRequest("请在人物或场景所属的项目中引用");
        long id;
        try { id = Long.parseLong(parts[1]); }
        catch (NumberFormatException invalid) { throw ApiException.badRequest("引用格式不正确"); }
        String table = kind == Kind.CHARACTER ? "character_asset" : "scene_asset";
        var row = db.fetchOne("select name,description from " + table + " where id=? and user_id=? and project_id=?", id, user, project);
        if (row == null) throw ApiException.notFound();
        return new Reference(kind, parts[1], row.get("name", String.class), null, TargetType.valueOf(kind.name()),
            CreativeSkill.clip(row.get("description", String.class), 500));
    }

    List<Reference> read(String stored) {
        if (stored == null) return List.of();
        try { return json.readValue(stored, new TypeReference<List<Reference>>() {}); }
        catch (java.io.IOException invalid) { throw new IllegalStateException("无法读取素材引用", invalid); }
    }

    String encode(List<Reference> references) {
        return json.valueToTree(references).toString();
    }

    String message(String instruction, String stored) {
        return stored == null || stored.equals("[]") ? instruction : instruction + PROMPT_SEPARATOR + stored;
    }

    void checkReplay(String stored, List<String> input) {
        var keys = read(stored).stream().map(Reference::key).toList();
        if (!keys.equals(input == null ? List.of() : input))
            throw ApiException.conflict("同一请求标识不能发送不同引用");
    }

    List<Reference> forRun(UUID run) {
        var stored = db.fetchOne("select asset_references from agent_chat_message where agent_run_id=?", run);
        return read(stored == null ? null : stored.get(0, String.class));
    }

    UUID recipeForRun(UUID run, TargetType type, UUID requested) {
        var recipes = forRun(run).stream().filter(reference -> reference.kind() == Kind.RECIPE).toList();
        if (recipes.isEmpty()) return requested;
        var matching = recipes.stream().filter(reference -> reference.targetType() == type)
            .map(reference -> UUID.fromString(reference.id())).toList();
        if (requested != null && matching.contains(requested)) return requested;
        if (matching.size() == 1 && requested == null) return matching.getFirst();
        if (matching.isEmpty()) throw ApiException.badRequest("引用的配方不适用于这类图片");
        throw ApiException.badRequest("请使用本轮引用中与目标匹配的配方版本");
    }
}
