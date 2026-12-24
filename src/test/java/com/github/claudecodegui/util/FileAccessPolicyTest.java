package com.github.claudecodegui.util;

import com.intellij.openapi.project.Project;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/** Outside, repository-internal and linked paths are never readable or writable through edit tracking. */
public class FileAccessPolicyTest {
    /** Holds a project and a sibling directory outside it. */
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private Path root;
    private Project project;

    @Before
    public void createProject() throws IOException {
        this.root = this.temporary.newFolder("project").toPath().toRealPath();
        this.project = (Project) Proxy.newProxyInstance(Project.class.getClassLoader(), new Class<?>[]{Project.class},
                (proxy, method, args) -> "getBasePath".equals(method.getName()) ? this.root.toString() : null);
    }

    @Test
    public void allowsAnOrdinaryProjectFile() {
        assertTrue(this.accessible(this.root.resolve("src/main.ts")));
    }

    @Test
    public void refusesTheRootAndOutsidePaths() {
        assertFalse(this.accessible(this.root));
        assertFalse(this.accessible(this.root.resolveSibling("outside.ts")));
    }

    @Test
    public void refusesRepositoryInternals() {
        assertFalse(this.accessible(this.root.resolve(".git/config")));
    }

    @Test
    public void refusesAPathThroughALinkedDirectory() throws Exception {
        Path outside = this.temporary.newFolder("outside").toPath();
        Path link = this.root.resolve("linked");
        createDirectoryLink(link, outside);
        assertFalse(this.accessible(link.resolve("file.ts")));
    }

    /** Junctions need no special rights on Windows, unlike symbolic links. */
    private static void createDirectoryLink(Path link, Path target) throws Exception {
        if (System.getProperty("os.name").startsWith("Windows")) {
            Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            assertEquals(0, process.waitFor());
        } else {
            Files.createSymbolicLink(link, target);
        }
        assumeTrue(Files.isDirectory(link));
    }

    private boolean accessible(Path path) {
        return FileAccessPolicy.isAccessible(this.project, path.toString());
    }
}
