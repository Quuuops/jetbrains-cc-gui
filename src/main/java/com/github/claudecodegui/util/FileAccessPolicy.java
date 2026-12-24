package com.github.claudecodegui.util;

import com.intellij.openapi.project.Project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Decides which files edit tracking may read back to the webview or roll back:
 * non-sensitive files inside the project that are reached without a symlink or junction.
 */
public final class FileAccessPolicy {

    private static final Pattern SENSITIVE_PATH = Pattern.compile(String.join("|",
            "(^|/)\\.(ssh|aws|gnupg|git)(/|$)",
            "(^|/)\\.(env(\\..*)?|npmrc|netrc|pypirc)$",
            "(^|/)\\.?(credentials|secrets?)(\\.(json|ya?ml|properties|xml|ini|toml|env))?$",
            "(^|/)id_(rsa|dsa|ecdsa|ed25519)[^/]*$",
            "\\.(pem|key|p12|pfx|jks|keystore)$"), Pattern.CASE_INSENSITIVE);

    private FileAccessPolicy() {
    }

    /** Returns the absolute form of a recorded or requested path. Relative paths resolve against {@code base}. */
    public static Path resolve(String filePath, String base) {
        Path path = Path.of(WslPathUtil.toVfsPath(filePath));
        if (!path.isAbsolute()) {
            path = Path.of(WslPathUtil.toVfsPath(base)).resolve(path);
        }
        return path.normalize();
    }

    /** {@code filePath} must be absolute. Anything that cannot be verified is refused. */
    public static boolean isAccessible(Project project, String filePath) {
        if (!ProjectPathUtils.isPathWithinProject(project, filePath)) {
            return false;
        }
        try {
            Path path = Path.of(WslPathUtil.toVfsPath(filePath)).normalize();
            if (isSensitive(path) || Files.exists(path) && isSensitive(path.toRealPath())) {
                return false;
            }
            List<String> roots = new ArrayList<>(ProjectPathUtils.getContentRootPaths(project));
            if (project.getBasePath() != null) {
                roots.add(project.getBasePath());
            }
            for (String root : roots) {
                Path rootPath = Path.of(WslPathUtil.toVfsPath(root)).normalize();
                if (path.startsWith(rootPath) && !path.equals(rootPath)) {
                    return !crossesLink(rootPath, path);
                }
            }
            return false;
        } catch (IOException | InvalidPathException e) {
            return false;
        }
    }

    private static boolean isSensitive(Path path) {
        return SENSITIVE_PATH.matcher(path.toString().replace('\\', '/')).find();
    }

    private static boolean crossesLink(Path root, Path path) throws IOException {
        Path current = root;
        for (Path segment : root.relativize(path)) {
            current = current.resolve(segment);
            try {
                BasicFileAttributes attributes =
                        Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                // Windows reports junctions as "other" rather than as symbolic links.
                if (attributes.isSymbolicLink() || attributes.isOther()) {
                    return true;
                }
            } catch (NoSuchFileException absent) {
                return false;
            }
        }
        return false;
    }
}
