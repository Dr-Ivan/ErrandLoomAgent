package com.errandloom.agent.tools.files;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class WorkspacePaths {
    private final Path root;

    WorkspacePaths(Path root) throws IOException {
        this.root = root.toRealPath();
        requireWorkspaceDirectory();
    }

    Path root() {
        return root;
    }

    String relative(Path path) {
        return path.equals(root) ? "." : root.relativize(path).toString();
    }

    Path resolve(String requestedPath) throws IOException {
        if (requestedPath == null || requestedPath.isBlank()) {
            throw new IllegalArgumentException("Укажи путь внутри рабочей папки.");
        }

        Path relativePath = root.getFileSystem().getPath(requestedPath);
        if (relativePath.getRoot() != null) {
            throw new IllegalArgumentException("Укажи путь относительно рабочей папки.");
        }

        Path candidate = root.resolve(relativePath).normalize();
        if (!candidate.startsWith(root)) {
            throw new IllegalArgumentException("Путь должен быть внутри рабочей папки.");
        }

        requireWorkspaceDirectory();
        if (candidate.equals(root)) {
            return root;
        }

        Path checked = root;
        for (Path name : root.relativize(candidate)) {
            requireAllowedName(name);
            checked = checked.resolve(name);
            if (!isOrdinary(readAttributes(checked))) {
                throw new IllegalArgumentException("Ссылка или специальный путь недоступны.");
            }
        }

        Path real = checked.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!real.startsWith(root)) {
            throw new IllegalArgumentException("Путь должен быть внутри рабочей папки.");
        }
        for (Path name : root.relativize(real)) {
            requireAllowedName(name);
        }
        return real;
    }

    Path resolveFile(String requestedPath) throws IOException {
        Path path = resolve(requestedPath);
        if (path.equals(root)) {
            throw new IllegalArgumentException("Укажи путь к файлу внутри рабочей папки.");
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Путь должен указывать на обычный файл.");
        }
        return path;
    }

    Listing scanDirectory(Path directory, int limit) throws IOException {
        requireDirectory(directory);
        List<Path> paths;
        try (var stream = Files.list(directory)) {
            paths = stream.limit(limit + 1L)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (UncheckedIOException exception) {
            throw exception.getCause();
        }

        var visible = new ArrayList<Child>();
        for (Path child : paths.subList(0, Math.min(paths.size(), limit))) {
            if (isAllowedName(child.getFileName())) {
                var attributes = readAttributes(child);
                if (isOrdinary(attributes)) {
                    visible.add(new Child(child, attributes.isDirectory()));
                }
            }
        }
        return new Listing(List.copyOf(visible), paths.size() > limit);
    }

    static BasicFileAttributes readAttributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean isOrdinary(BasicFileAttributes attributes) {
        return !attributes.isSymbolicLink() && !attributes.isOther()
                && (attributes.isRegularFile() || attributes.isDirectory());
    }

    private static boolean isAllowedName(Path name) {
        String lowerCaseName = name.toString().toLowerCase(Locale.ROOT);
        return !(lowerCaseName.equals(".git") || lowerCaseName.equals(".env")
                || (lowerCaseName.startsWith(".env.") && !lowerCaseName.equals(".env.example")));
    }

    private void requireWorkspaceDirectory() throws IOException {
        requireDirectory(root);
    }

    private static void requireDirectory(Path directory) throws IOException {
        var attributes = readAttributes(directory);
        if (!attributes.isDirectory() || !isOrdinary(attributes)) {
            throw new IOException("Путь должен указывать на обычный каталог.");
        }
    }

    private static void requireAllowedName(Path name) {
        if (!isAllowedName(name)) {
            throw new IllegalArgumentException("Доступ к служебному пути запрещён.");
        }
    }

    static String displayName(Path path) {
        return path.getFileName().toString().replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", "?");
    }

    record Child(Path path, boolean directory) {}

    record Listing(List<Child> children, boolean truncated) {}
}
