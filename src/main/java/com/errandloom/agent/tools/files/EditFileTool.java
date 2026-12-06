package com.errandloom.agent.tools.files;

import com.errandloom.agent.core.Tool;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.Map;
import java.util.Objects;

final class EditFileTool implements Tool {
    private static final Definition DEFINITION = new Definition(
            "edit_file",
            "Заменить один точный фрагмент существующего UTF-8 файла после подтверждения владельца.",
            Map.of("path", new Parameter("Путь к файлу относительно рабочей папки.", true),
                    "old_text", new Parameter("Непустой старый фрагмент, который встречается ровно один раз.", true),
                    "new_text", new Parameter("Новый текст. Пустая строка удаляет старый фрагмент.", true)));

    private final WorkspacePaths workspace;
    private final ProjectInstructions instructions;
    private final EditApproval approval;

    EditFileTool(WorkspacePaths workspace, ProjectInstructions instructions, EditApproval approval) {
        this.workspace = workspace;
        this.instructions = instructions;
        this.approval = Objects.requireNonNull(approval);
    }

    @Override
    public Definition definition() {
        return DEFINITION;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String requestedPath = arguments.get("path");
        Path file = workspace.resolveFile(requestedPath);
        requireCurrentInstructions(file);
        if (!Files.isWritable(file)) {
            throw new Rejected("Файл доступен только для чтения.");
        }

        String oldText = arguments.get("old_text");
        String newText = arguments.get("new_text");
        if (oldText == null || oldText.isEmpty() || newText == null || oldText.equals(newText)) {
            throw new Rejected("Укажи непустой old_text и отличающийся от него new_text.");
        }
        if (newText.length() > WorkspaceText.MAX_FILE_BYTES) {
            throw new Rejected("Размер правки превышает 8 КиБ.");
        }

        String original = WorkspaceText.read(file);
        int match = original.indexOf(oldText);
        if (match < 0 || original.indexOf(oldText, match + 1) >= 0) {
            throw new Rejected("Старый фрагмент должен встречаться ровно один раз.");
        }
        String replacement = original.substring(0, match) + newText + original.substring(match + oldText.length());
        byte[] bytes = WorkspaceText.encodeEdit(replacement);
        int line = 1 + (int) original.substring(0, match).chars().filter(character -> character == '\n').count();

        var preview = new EditApproval.Preview(workspace.relative(file), line, oldText, newText);
        if (!approval.confirm(preview)) {
            throw new Rejected("Владелец не подтвердил правку.");
        }

        verifyOriginal(requestedPath, file, original);
        replaceAtomically(requestedPath, file, original, bytes);
        return "Правка применена.";
    }

    private void requireCurrentInstructions(Path file) throws IOException {
        if (!instructions.prepare(file.getParent())) {
            throw new Rejected("Инструкции AGENTS.md обновлены. Сформируй правку с учётом контекста.");
        }
    }

    private void verifyOriginal(String requestedPath, Path file, String original) throws IOException {
        Path current = workspace.resolveFile(requestedPath);
        if (!current.equals(file) || !WorkspaceText.read(current).equals(original)) {
            throw new Rejected("Файл изменился после предпросмотра. Сформируй правку заново.");
        }
        requireCurrentInstructions(current);
    }

    private void replaceAtomically(String requestedPath, Path file, String original, byte[] bytes) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), ".errandloom-edit-", ".tmp");
        try {
            copyAccess(file, temporary);
            Files.write(temporary, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS);
            verifyOriginal(requestedPath, file, original);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException exception) {
                throw new Rejected("Файловая система не поддерживает атомарную замену.");
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void copyAccess(Path source, Path target) throws IOException {
        var posix = Files.getFileAttributeView(source, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            var attributes = posix.readAttributes();
            var targetView = Files.getFileAttributeView(target, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            var current = targetView.readAttributes();
            if (!current.owner().equals(attributes.owner())) {
                targetView.setOwner(attributes.owner());
            }
            if (!current.group().equals(attributes.group())) {
                targetView.setGroup(attributes.group());
            }
            if (!current.permissions().equals(attributes.permissions())) {
                targetView.setPermissions(attributes.permissions());
            }
        }
        var acl = Files.getFileAttributeView(source, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl != null) {
            var targetView = Files.getFileAttributeView(target, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            var owner = acl.getOwner();
            if (!targetView.getOwner().equals(owner)) {
                targetView.setOwner(owner);
            }
            var entries = acl.getAcl();
            if (!targetView.getAcl().equals(entries)) {
                targetView.setAcl(entries);
            }
        }
        var dos = Files.getFileAttributeView(source, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (dos != null) {
            var attributes = dos.readAttributes();
            if (attributes.isReadOnly()) {
                throw new Rejected("Файл доступен только для чтения.");
            }
            var targetView = Files.getFileAttributeView(target, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isHidden()) {
                targetView.setHidden(true);
            }
            if (attributes.isSystem()) {
                targetView.setSystem(true);
            }
        }
    }
}
