package com.errandloom.agent.tools.files;

import com.errandloom.agent.core.Tool;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class SkillCatalog {
    private static final String DIRECTORY = ".agents/skills";
    private static final String FILE_NAME = "SKILL.md";
    private static final int MAX_ENTRIES = 32;
    private static final int MAX_METADATA_BYTES = 8 * 1024;
    private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern FENCE = Pattern.compile("(?m)^---[ \\t]*\\r?$");
    private static final YAMLMapper YAML = YAMLMapper.builder(YAMLFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).build())
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private static final Tool.Definition LOAD_SKILL = new Tool.Definition(
            "load_skill",
            "Загрузить инструкции выбранного навыка из каталога рабочей папки.",
            Map.of("name", new Tool.Parameter("Имя навыка из каталога.", true)));

    private final WorkspacePaths workspace;
    private final Map<String, Skill> skills;

    private SkillCatalog(WorkspacePaths workspace, Map<String, Skill> skills) {
        this.workspace = workspace;
        this.skills = Map.copyOf(skills);
    }

    static SkillCatalog discover(WorkspacePaths workspace) throws IOException {
        WorkspacePaths.Listing listing;
        try {
            listing = workspace.scanDirectory(workspace.resolve(DIRECTORY), MAX_ENTRIES);
        } catch (NoSuchFileException exception) {
            return new SkillCatalog(workspace, Map.of());
        }
        if (listing.truncated()) {
            throw new Tool.Rejected("Превышено количество записей в каталоге навыков.");
        }

        var discovered = new LinkedHashMap<String, Skill>();
        int bytes = 0;
        for (var child : listing.children()) {
            if (!child.directory()) {
                continue;
            }
            String source = workspace.relative(child.path().resolve(FILE_NAME));
            Skill metadata;
            try {
                metadata = readSkill(workspace, source).metadata();
            } catch (IOException | IllegalArgumentException exception) {
                continue;
            }
            bytes += (metadata.name() + metadata.description() + metadata.source())
                    .getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_METADATA_BYTES) {
                throw new Tool.Rejected("Превышен лимит описаний навыков.");
            }
            discovered.put(metadata.name(), metadata);
        }
        return new SkillCatalog(workspace, discovered);
    }

    List<Skill> metadata() {
        return skills.values().stream().sorted(Comparator.comparing(Skill::name)).toList();
    }

    LoadedSkill load(String name) throws IOException {
        Skill skill = name == null ? null : skills.get(name);
        if (skill == null) {
            throw new Tool.Rejected("Имя отсутствует в каталоге навыков.");
        }
        LoadedSkill loaded = readSkill(workspace, skill.source());
        if (!skill.equals(loaded.metadata())) {
            throw new Tool.Rejected("Описание навыка изменилось. Запусти поручение заново.");
        }
        return loaded;
    }

    Tool activationTool() {
        return new Tool() {
            @Override
            public Definition definition() {
                return LOAD_SKILL;
            }

            @Override
            public String execute(Map<String, String> arguments) throws IOException {
                LoadedSkill skill = load(arguments.get("name"));
                return "Инструкции навыка " + skill.metadata().name() + " из " + skill.metadata().source()
                        + "\n" + skill.instructions();
            }
        };
    }

    private static LoadedSkill readSkill(WorkspacePaths workspace, String source) throws IOException {
        Path file = workspace.resolveFile(source);
        String document = WorkspaceText.read(file);
        if (document.startsWith("\uFEFF")) {
            document = document.substring(1);
        }
        var fences = FENCE.matcher(document);
        if (!fences.find() || fences.start() != 0) {
            throw invalidSkill();
        }
        int headerStart = fences.end();
        if (!fences.find()) {
            throw invalidSkill();
        }

        var header = YAML.readTree(document.substring(headerStart, fences.start()));
        if (header == null || !header.isObject()) {
            throw invalidSkill();
        }
        String name = header.path("name").textValue();
        String description = header.path("description").textValue();
        if (name == null || name.length() > 64 || !NAME.matcher(name).matches()
                || !name.equals(file.getParent().getFileName().toString())
                || description == null || description.isBlank()
                || description.codePointCount(0, description.length()) > 1024) {
            throw invalidSkill();
        }

        String body = document.substring(fences.end());
        if (body.startsWith("\n")) {
            body = body.substring(1);
        }
        return new LoadedSkill(new Skill(name, description, source), body);
    }

    private static Tool.Rejected invalidSkill() {
        return new Tool.Rejected("Некорректный заголовок SKILL.md.");
    }

    record Skill(String name, String description, String source) {}

    record LoadedSkill(Skill metadata, String instructions) {}
}
