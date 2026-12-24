package com.github.claudecodegui.handler.history;

import com.github.claudecodegui.bridge.NodeDetector;
import com.github.claudecodegui.handler.core.HandlerContext;
import com.github.claudecodegui.util.ClaudeConfigDir;
import com.github.claudecodegui.util.FileAccessPolicy;
import com.github.claudecodegui.util.JsUtils;
import com.github.claudecodegui.util.PathUtils;
import com.github.claudecodegui.util.ProjectPathUtils;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Collects the file edits of a whole Claude session: the main transcript and every
 * subagent transcript, independent of which messages the chat currently has loaded.
 * Anything that makes the collection unreliable is reported instead of hidden.
 */
class SessionEditHistoryService {

    private static final Logger LOG = Logger.getInstance(SessionEditHistoryService.class);
    // The session ID names a file, so it may not contain path characters.
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_:-]{1,256}");
    private static final Gson GSON = new Gson();
    private static final String MAIN_AGENT = "main";
    // Mirrors the webview's toolConstants. Java decides what counts, so a request cannot narrow it.
    private static final Set<String> EDIT_TOOLS = Set.of(
            "write", "write_file", "edit", "edit_file", "replace_file_content", "multi_replace_file_content",
            "replace_string", "write_to_file", "notebookedit", "create_file", "multiedit", "search_replace",
            "searchreplace", "str_replace", "strreplace", "apply_patch", "file_change", "create_new_file",
            "replace_text_in_file");
    private static final Set<String> SHELL_TOOLS = Set.of(
            "bash", "powershell", "pwsh", "run_terminal_cmd", "exec_command", "execute_command", "shell_command", "run_command");
    private static final Set<String> AGENT_TOOLS = Set.of("task", "agent", "spawn_agent", "invoke_subagent");
    private static final Set<String> PATCH_TOOLS = Set.of("apply_patch", "file_change");
    private static final List<String> PATH_KEYS = List.of(
            "file_path", "filePath", "path", "target_file", "targetFile", "notebook_path", "pathInProject");
    private static final Pattern PATCH_HEADER =
            Pattern.compile("(?m)^\\*\\*\\* (?:Add File|Update File|Delete File|Move to): (.+?)\\s*$");

    private final HandlerContext context;

    SessionEditHistoryService(HandlerContext context) {
        this.context = context;
    }

    void handleLoadSessionEdits(String content) {
        CompletableFuture.runAsync(() -> {
            JsonObject response = new JsonObject();
            try {
                JsonObject request = JsonParser.parseString(content).getAsJsonObject();
                String sessionId = requireId(request, "sessionId", SESSION_ID);
                response.addProperty("sessionId", sessionId);
                response.addProperty("requestId", requireId(request, "requestId", REQUEST_ID));
                collect(findTranscript(sessionId), response);
                withholdInaccessible(response);
                response.add("roots", projectRoots());
                response.addProperty("success", true);
            } catch (Exception e) {
                LOG.warn("[SessionEdits] Failed to collect session edits: " + e.getMessage(), e);
                response.addProperty("success", false);
            }
            send(response);
        }, AppExecutorUtil.getAppExecutorService());
    }

    private static String requireId(JsonObject request, String name, Pattern pattern) {
        String value = text(request, name);
        if (value == null || !pattern.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + name);
        }
        return value;
    }

    /** Removes edits of sensitive, outside or unidentifiable files before anything reaches the webview. */
    private void withholdInaccessible(JsonObject response) {
        JsonArray visible = new JsonArray();
        JsonArray excluded = new JsonArray();
        for (JsonElement element : response.getAsJsonArray("records")) {
            JsonObject record = element.getAsJsonObject();
            if (isAccessible(record)) {
                visible.add(record);
            } else {
                excluded.add(record.get("toolUseId"));
            }
        }
        response.add("records", visible);
        response.add("excluded", excluded);
    }

    boolean isAccessible(JsonObject record) {
        Set<String> paths = recordedPaths(record);
        String base = recordedBase(record);
        try {
            return !paths.isEmpty() && paths.stream().allMatch(path -> FileAccessPolicy.isAccessible(
                    context.getProject(), FileAccessPolicy.resolve(path, base).toString()));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /** The directory that relative paths of this record refer to. */
    String recordedBase(JsonObject record) {
        // MCP tools address files from the project root they name.
        String projectPath = text(toolFields(record), "projectPath");
        if (projectPath != null && !projectPath.isBlank()) {
            return projectPath;
        }
        String cwd = text(record, "cwd");
        if (cwd == null && context.getSession() != null) {
            cwd = context.getSession().getCwd();
        }
        return cwd != null ? cwd : context.getProject().getBasePath();
    }

    /** Every file the call names. Empty when it cannot be told which files it touched. */
    static Set<String> recordedPaths(JsonObject record) {
        Set<String> paths = new LinkedHashSet<>();
        JsonObject fields = toolFields(record);
        addPaths(fields, paths);
        JsonElement edits = fields.get("edits");
        if (edits != null && edits.isJsonArray()) {
            for (JsonElement edit : edits.getAsJsonArray()) {
                if (edit.isJsonObject()) {
                    addPaths(edit.getAsJsonObject(), paths);
                }
            }
        }
        if (PATCH_TOOLS.contains(normalizedName(record))) {
            for (var field : fields.entrySet()) {
                String value = text(fields, field.getKey());
                if (value != null) {
                    PATCH_HEADER.matcher(value).results().forEach(match -> paths.add(match.group(1)));
                }
            }
        }
        return paths;
    }

    private static void addPaths(JsonObject fields, Set<String> paths) {
        for (String key : PATH_KEYS) {
            String path = text(fields, key);
            if (path != null && !path.isBlank()) {
                paths.add(path);
            }
        }
    }

    /** The call's arguments, unwrapped from the MCP envelope when there is one. */
    private static JsonObject toolFields(JsonObject record) {
        JsonElement input = record.get("input");
        if (input == null || !input.isJsonObject()) {
            return new JsonObject();
        }
        JsonElement arguments = input.getAsJsonObject().get("arguments");
        return arguments != null && arguments.isJsonObject() ? arguments.getAsJsonObject() : input.getAsJsonObject();
    }

    static String normalizedName(JsonObject record) {
        return normalizedName(text(record, "name"));
    }

    private static String normalizedName(String rawName) {
        return rawName.toLowerCase(Locale.ROOT).replaceFirst("^mcp__.+?__", "").replaceAll("[\\s-]+", "_");
    }

    static boolean isFailed(JsonObject record) {
        JsonObject result = record.getAsJsonObject("result");
        return result != null && "true".equals(text(result, "is_error"));
    }

    Path findTranscript(String sessionId) throws IOException {
        Set<String> directories = new LinkedHashSet<>();
        var session = context.getSession();
        if (session != null && session.getCwd() != null) {
            directories.add(session.getCwd());
        }
        directories.add(context.getProject().getBasePath());
        boolean wsl = NodeDetector.isWslPath(NodeDetector.getInstance().getCachedNodePath());
        for (String directory : directories) {
            String path = wsl ? NodeDetector.convertToWslPath(directory) : directory;
            for (String key : PathUtils.getSanitizedPathCandidates(path)) {
                Path file = ClaudeConfigDir.current().resolve("projects").resolve(key).resolve(sessionId + ".jsonl");
                if (Files.isRegularFile(file)) {
                    return file;
                }
            }
        }
        throw new IOException("Session transcript not found");
    }

    private JsonArray projectRoots() {
        Set<String> roots = new LinkedHashSet<>();
        roots.add(context.getProject().getBasePath());
        roots.addAll(ProjectPathUtils.getContentRootPaths(context.getProject()));
        JsonArray result = new JsonArray();
        roots.forEach(result::add);
        return result;
    }

    /** What one transcript file contributes. */
    private static final class Transcript {
        private final Map<String, JsonObject> edits = new LinkedHashMap<>();
        /** Agent tool calls that succeeded or are still open, mapped to "may still be running". */
        private final Map<String, Boolean> agentCalls = new LinkedHashMap<>();
        private final Set<String> rewoundToolUseIds = new HashSet<>();
        private boolean usesUntrackedTools;
        private boolean damaged;
        private boolean completed;
    }

    static void collect(Path mainFile, JsonObject response) throws IOException {
        Transcript main = read(mainFile, MAIN_AGENT);
        List<Transcript> transcripts = new ArrayList<>(List.of(main));
        Map<String, Boolean> agentCalls = new HashMap<>(main.agentCalls);
        Map<String, Transcript> agents = new LinkedHashMap<>();

        for (Path file : subagentTranscripts(mainFile)) {
            String agentId = agentToolUseId(file);
            Transcript agent = read(file, agentId);
            agents.put(agentId, agent);
            transcripts.add(agent);
            agentCalls.putAll(agent.agentCalls);
        }

        boolean missingAgent = agentCalls.keySet().stream().anyMatch(id -> !agents.containsKey(id));
        boolean unfinished = agents.entrySet().stream()
                .anyMatch(agent -> !agent.getValue().completed && agentCalls.getOrDefault(agent.getKey(), true));

        // Whatever a rewound agent launched was left behind with it.
        Set<String> rewound = new HashSet<>(main.rewoundToolUseIds);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (var agent : agents.entrySet()) {
                grew |= rewound.contains(agent.getKey()) && rewound.addAll(agent.getValue().agentCalls.keySet());
            }
        }

        JsonArray records = new JsonArray();
        Set<String> seen = new HashSet<>();
        for (Transcript transcript : transcripts) {
            for (var edit : transcript.edits.entrySet()) {
                if (!seen.add(edit.getKey())) {
                    continue;
                }
                JsonObject record = edit.getValue();
                String agentId = record.get("agentId").getAsString();
                record.addProperty("rewound", rewound.contains(edit.getKey()) || rewound.contains(agentId));
                records.add(record);
            }
        }

        JsonArray problems = new JsonArray();
        if (transcripts.stream().anyMatch(transcript -> transcript.damaged)) {
            problems.add("damaged");
        }
        if (missingAgent) {
            problems.add("missing");
        }
        if (unfinished) {
            problems.add("running");
        }
        if (transcripts.stream().anyMatch(transcript -> transcript.usesUntrackedTools)) {
            problems.add("shell");
        }
        boolean unidentified = records.asList().stream().map(JsonElement::getAsJsonObject)
                .anyMatch(record -> !isFailed(record) && recordedPaths(record).isEmpty());
        if (unidentified) {
            problems.add("unknown");
        }
        response.add("problems", problems);
        response.add("records", records);
    }

    private static List<Path> subagentTranscripts(Path mainFile) throws IOException {
        Path subagents = mainFile.resolveSibling(mainFile.getFileName().toString().replaceFirst("\\.jsonl$", ""))
                .resolve("subagents");
        if (!Files.isDirectory(subagents)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.walk(subagents)) {
            return stream.filter(path -> path.getFileName().toString().matches("agent-.+\\.jsonl")).sorted().toList();
        }
    }

    /** Changes whenever any transcript of the session is written, added or removed. */
    static String stamp(Path mainFile) throws IOException {
        List<Path> files = new ArrayList<>(List.of(mainFile));
        files.addAll(subagentTranscripts(mainFile));
        StringBuilder stamp = new StringBuilder();
        for (Path file : files) {
            stamp.append(file).append(':').append(Files.size(file))
                    .append(':').append(Files.getLastModifiedTime(file).toMillis()).append(';');
        }
        return stamp.toString();
    }

    /** Subagents are identified by the Agent call that launched them, as the live chat does. */
    private static String agentToolUseId(Path file) {
        String name = file.getFileName().toString().replaceFirst("\\.jsonl$", "");
        try {
            JsonObject meta = JsonParser.parseString(
                    Files.readString(file.resolveSibling(name + ".meta.json"), StandardCharsets.UTF_8)).getAsJsonObject();
            String toolUseId = text(meta, "toolUseId");
            if (toolUseId != null) {
                return toolUseId;
            }
        } catch (IOException | JsonParseException | IllegalStateException e) {
            LOG.debug("[SessionEdits] No readable metadata for " + name);
        }
        return name.substring("agent-".length());
    }

    private static Transcript read(Path file, String agentId) throws IOException {
        Transcript transcript = new Transcript();
        Map<String, Integer> lineOfUuid = new HashMap<>();
        Set<String> parentsWithChildren = new HashSet<>();
        List<String> toolUseIds = new ArrayList<>();
        List<Integer> toolUseLines = new ArrayList<>();
        int line = 0;
        // Replace malformed bytes: a torn multi-byte character must surface as a damaged line.
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(Files.newInputStream(file), decoder))) {
            for (String raw = reader.readLine(); raw != null; raw = reader.readLine()) {
                if (raw.isBlank()) {
                    continue;
                }
                JsonObject entry;
                try {
                    entry = JsonParser.parseString(raw).getAsJsonObject();
                } catch (JsonParseException | IllegalStateException e) {
                    transcript.damaged = true;
                    continue;
                }
                line++;

                // Rewinding forks the transcript in place: a new prompt hangs off an entry that
                // already has a child. Everything recorded in between was left behind.
                if (MAIN_AGENT.equals(agentId) && entry.has("parentUuid")) {
                    String parent = text(entry, "parentUuid");
                    if (!parentsWithChildren.add(parent) && isUserPrompt(entry)) {
                        int forkLine = parent == null ? 0 : lineOfUuid.getOrDefault(parent, 0);
                        for (int i = 0; i < toolUseIds.size(); i++) {
                            if (toolUseLines.get(i) > forkLine) {
                                transcript.rewoundToolUseIds.add(toolUseIds.get(i));
                            }
                        }
                    }
                }
                String uuid = text(entry, "uuid");
                if (uuid != null) {
                    lineOfUuid.put(uuid, line);
                }

                JsonElement content = messageContent(entry);
                String type = text(entry, "type");
                if ("assistant".equals(type)) {
                    String stopReason = text(entry.getAsJsonObject("message"), "stop_reason");
                    transcript.completed = stopReason != null && !"tool_use".equals(stopReason);
                }
                if (content == null || !content.isJsonArray()) {
                    continue;
                }
                for (JsonElement element : content.getAsJsonArray()) {
                    if (!element.isJsonObject()) {
                        continue;
                    }
                    JsonObject block = element.getAsJsonObject();
                    if ("tool_use".equals(text(block, "type"))) {
                        String id = text(block, "id");
                        if (id != null) {
                            toolUseIds.add(id);
                            toolUseLines.add(line);
                            readToolUse(transcript, block, id, agentId, entry);
                        }
                    } else if ("tool_result".equals(text(block, "type"))) {
                        readToolResult(transcript, block, entry);
                    }
                }
            }
        }
        return transcript;
    }

    private static void readToolUse(Transcript transcript, JsonObject block, String id, String agentId,
                                    JsonObject entry) {
        String rawName = text(block, "name");
        if (rawName == null) {
            return;
        }
        String name = normalizedName(rawName);
        if (AGENT_TOOLS.contains(name)) {
            transcript.agentCalls.put(id, true);
        } else if (EDIT_TOOLS.contains(name)) {
            JsonObject record = new JsonObject();
            record.addProperty("toolUseId", id);
            record.addProperty("agentId", agentId);
            record.addProperty("name", rawName);
            record.add("input", block.get("input"));
            record.addProperty("start", time(entry));
            record.addProperty("cwd", text(entry, "cwd"));
            transcript.edits.putIfAbsent(id, record);
        } else if (SHELL_TOOLS.contains(name) || rawName.toLowerCase(Locale.ROOT).startsWith("mcp__")) {
            transcript.usesUntrackedTools = true;
        }
    }

    private static void readToolResult(Transcript transcript, JsonObject block, JsonObject entry) {
        String id = text(block, "tool_use_id");
        if (id == null) {
            return;
        }
        if (transcript.agentCalls.containsKey(id)) {
            JsonElement outcome = entry.get("toolUseResult");
            boolean async = outcome != null && outcome.isJsonObject()
                    && ("async_launched".equals(text(outcome.getAsJsonObject(), "status"))
                    || "true".equals(text(outcome.getAsJsonObject(), "isAsync")));
            if (async) {
                transcript.agentCalls.put(id, true);
            } else if ("true".equals(text(block, "is_error"))) {
                // A refused launch leaves no transcript behind.
                transcript.agentCalls.remove(id);
            } else {
                transcript.agentCalls.put(id, false);
            }
        }
        JsonObject record = transcript.edits.get(id);
        if (record != null) {
            record.add("result", block);
            record.addProperty("end", time(entry));
        }
    }

    private static boolean isUserPrompt(JsonObject entry) {
        if (!"user".equals(text(entry, "type")) || "true".equals(text(entry, "isMeta"))
                || "true".equals(text(entry, "isSidechain")) || "true".equals(text(entry, "isCompactSummary"))) {
            return false;
        }
        JsonElement content = messageContent(entry);
        if (content == null) {
            return false;
        }
        if (content.isJsonPrimitive()) {
            return !content.getAsString().startsWith("[Request interrupted");
        }
        boolean hasPromptBlock = false;
        for (JsonElement element : content.getAsJsonArray()) {
            JsonObject block = element.getAsJsonObject();
            String type = text(block, "type");
            if ("tool_result".equals(type)) {
                return false;
            }
            String value = text(block, "text");
            hasPromptBlock |= value == null || !value.startsWith("[Request interrupted");
        }
        return hasPromptBlock;
    }

    private static JsonElement messageContent(JsonObject entry) {
        JsonElement message = entry.get("message");
        return message != null && message.isJsonObject() ? message.getAsJsonObject().get("content") : null;
    }

    private static Long time(JsonObject entry) {
        String timestamp = text(entry, "timestamp");
        if (timestamp == null) {
            return null;
        }
        try {
            return Instant.parse(timestamp).toEpochMilli();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String text(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private void send(JsonObject response) {
        if (context.getProject() == null || context.getProject().isDisposed()) {
            return;
        }
        String json = GSON.toJson(response);
        String transferId = UUID.randomUUID().toString();
        List<String> chunks = HistoryPayloadSplitter.splitHistoryPayload(json);
        for (int i = 0; i < chunks.size(); i++) {
            context.callJavaScript("onSessionEditsChunk", transferId,
                    JsUtils.escapeJs(chunks.get(i)), String.valueOf(i == chunks.size() - 1));
        }
    }
}
