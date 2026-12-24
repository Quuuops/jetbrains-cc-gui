package com.github.claudecodegui.handler.history;

import com.github.claudecodegui.handler.core.HandlerContext;
import com.github.claudecodegui.session.ClaudeSession;
import com.github.claudecodegui.util.ClaudeConfigDir;
import com.github.claudecodegui.util.PathUtils;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertThrows;

/** Rollback is allowed only for the latest edits that the transcripts on disk prove. */
public class SessionDiscardGuardTest {
    private static final String SESSION_ID = "guard-session";

    /** Holds the project and the Claude configuration directory. */
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private final List<String> lines = new ArrayList<>();
    private Path file;
    private Path transcript;
    private SessionDiscardGuard guard;

    @Before
    public void createSession() throws IOException {
        Path root = this.temporary.newFolder("project").toPath().toRealPath();
        Path config = this.temporary.newFolder("config").toPath();
        ClaudeConfigDir.setSettingReaderForTests(config::toString);
        this.file = Files.writeString(root.resolve("edited.ts"), "two\n");
        String key = PathUtils.getSanitizedPathCandidates(root.toString()).iterator().next();
        this.transcript = Files.createDirectories(config.resolve("projects").resolve(key))
                .resolve(SESSION_ID + ".jsonl");
        Project project = (Project) Proxy.newProxyInstance(Project.class.getClassLoader(), new Class<?>[]{Project.class},
                (proxy, method, args) -> "getBasePath".equals(method.getName()) ? root.toString() : null);
        HandlerContext context = new HandlerContext(project, null, null, null, null);
        ClaudeSession session = new ClaudeSession(null, null, null, null);
        session.setCwd(root.toString());
        session.getState().setSessionId(SESSION_ID);
        session.getState().setProvider("claude");
        context.setSession(session);
        this.guard = new SessionDiscardGuard(context);
        this.recordEdit("first", this.file, "zero", "one", 1);
        this.recordEdit("second", this.file, "one", "two", 2);
        this.writeTranscript();
    }

    @After
    public void restoreConfigDirectory() {
        ClaudeConfigDir.setSettingReaderForTests(null);
    }

    @Test
    public void allowsTheLatestRecordedEdits() {
        this.verify(operation("second", "one", "two"));
        this.verify(operation("first", "zero", "one"), operation("second", "one", "two"));
    }

    @Test
    public void refusesAnEditThatALaterOneFollows() {
        assertThrows(IllegalArgumentException.class, () -> this.verify(operation("first", "zero", "one")));
    }

    @Test
    public void refusesAChangeThatDiffersFromTheRecordedOne() {
        assertThrows(IllegalArgumentException.class, () -> this.verify(operation("second", "other", "two")));
    }

    @Test
    public void refusesToDeleteAFileTheSessionDidNotCreate() {
        assertThrows(IllegalArgumentException.class,
                () -> this.guard.authorize(SESSION_ID, false).verify(new SessionDiscardGuard.Target(
                        this.file.toString(), "A", operations(operation("second", "one", "two")))));
    }

    @Test
    public void refusesAnotherSession() {
        assertThrows(IllegalArgumentException.class, () -> this.guard.authorize("other-session", false));
    }

    @Test
    public void refusesWhenTheHistoryChangesBeforeTheWrite() throws IOException {
        SessionDiscardGuard.Authorization authorization = this.guard.authorize(SESSION_ID, false);
        Files.writeString(this.transcript, "{\"type\":\"summary\"}\n", StandardOpenOption.APPEND);
        assertThrows(IllegalArgumentException.class, authorization::recheck);
    }

    @Test
    public void refusesADamagedHistory() throws IOException {
        Files.writeString(this.transcript, "{torn\n", StandardOpenOption.APPEND);
        assertThrows(IllegalArgumentException.class, () -> this.guard.authorize(SESSION_ID, false));
    }

    @Test
    public void allowsOnlySingleFileDiscardAfterAShellCommand() throws IOException {
        this.lines.add(toolUse("shell", "Bash", new JsonObject(), 3));
        this.writeTranscript();
        this.guard.authorize(SESSION_ID, false);
        assertThrows(IllegalArgumentException.class, () -> this.guard.authorize(SESSION_ID, true));
    }

    @Test
    public void refusesARewindAfterEditsOutsideTheProject() throws IOException {
        this.guard.authorizeRewind(SESSION_ID);
        this.recordEdit("outside", this.temporary.getRoot().toPath().resolve("outside.ts"), "a", "b", 3);
        this.writeTranscript();
        assertThrows(IllegalArgumentException.class, () -> this.guard.authorizeRewind(SESSION_ID));
    }

    @Test
    public void refusesExtraOrMistypedFieldsThatTheUndoPlanWouldFollow() {
        for (String key : List.of("patch", "moveFrom", "fileChangeKind")) {
            JsonObject operation = operation("second", "one", "two");
            JsonArray wrapped = new JsonArray();
            wrapped.add("add");
            operation.add(key, wrapped);
            assertThrows(key, IllegalArgumentException.class, () -> this.verify(operation));
        }
    }

    @Test
    public void refusesToBlankAFileWhosePreviousContentWasNotRecorded() throws IOException {
        this.recordEdit("overwrite", this.file, "", "two\n", 3);
        this.writeTranscript();
        assertThrows(IllegalArgumentException.class, () -> this.verify(operation("overwrite", "", "two\n")));
    }

    @Test
    public void staysUsableAfterAnMcpEditInTheSession() throws IOException {
        JsonObject input = new JsonObject();
        input.addProperty("pathInProject", "other.ts");
        input.addProperty("projectPath", this.file.getParent().toString());
        this.lines.add(toolUse("mcp", "mcp__jetbrains__create_new_file", input, 3));
        this.writeTranscript();
        this.verify(operation("second", "one", "two"));
    }

    private void verify(JsonObject... operations) {
        this.guard.authorize(SESSION_ID, false)
                .verify(new SessionDiscardGuard.Target(this.file.toString(), "M", operations(operations)));
    }

    private static JsonArray operations(JsonObject... operations) {
        JsonArray array = new JsonArray();
        for (JsonObject operation : operations) {
            array.add(operation);
        }
        return array;
    }

    private static JsonObject operation(String toolUseId, String oldText, String newText) {
        JsonArray key = new JsonArray();
        key.add("claude");
        key.add(toolUseId);
        key.add("edited.ts");
        JsonObject operation = new JsonObject();
        operation.addProperty("ledgerKey", key.toString());
        operation.addProperty("oldString", oldText);
        operation.addProperty("newString", newText);
        return operation;
    }

    private void recordEdit(String id, Path target, String oldText, String newText, int second) {
        JsonObject input = new JsonObject();
        input.addProperty("file_path", target.toString());
        input.addProperty("old_string", oldText);
        input.addProperty("new_string", newText);
        this.lines.add(toolUse(id, "Edit", input, second));
        JsonObject result = new JsonObject();
        result.addProperty("type", "tool_result");
        result.addProperty("tool_use_id", id);
        result.addProperty("content", "ok");
        this.lines.add(entry("user", result, second));
    }

    private static String toolUse(String id, String name, JsonObject input, int second) {
        JsonObject block = new JsonObject();
        block.addProperty("type", "tool_use");
        block.addProperty("id", id);
        block.addProperty("name", name);
        block.add("input", input);
        return entry("assistant", block, second);
    }

    private static String entry(String type, JsonObject block, int second) {
        JsonArray content = new JsonArray();
        content.add(block);
        JsonObject message = new JsonObject();
        message.add("content", content);
        JsonObject entry = new JsonObject();
        entry.addProperty("type", type);
        entry.addProperty("timestamp", "2026-01-01T00:00:0" + second + "Z");
        entry.add("message", message);
        return entry.toString();
    }

    private void writeTranscript() throws IOException {
        Files.write(this.transcript, this.lines);
    }
}
