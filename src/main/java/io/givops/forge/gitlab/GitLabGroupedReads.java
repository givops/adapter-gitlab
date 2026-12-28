package io.givops.forge.gitlab;

import io.givops.forge.model.ForgeException;
import io.givops.forge.model.ForgeModels.Branch;
import io.givops.forge.model.ForgeModels.ConflictState;
import io.givops.forge.model.ForgeModels.Pipeline;
import io.givops.forge.model.ForgeModels.PipelineKey;
import io.givops.forge.port.ForgeRequestGate;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads what REST only exposes one merge request or one branch at a time: head and branch pipelines, discussions and
 * approvals. Anything GitLab leaves out or reports ambiguously is absent from the result, for the caller to read with REST.
 */
final class GitLabGroupedReads {
    // Together these stay under GitLab's default complexity limit of 250 for an authenticated query.
    static final int MERGE_REQUESTS = 50;
    static final int BRANCHES = 8;
    private static final int APPROVALS = 100;
    private static final int PIPELINES = 5;
    private static final String PROJECT = "gid://gitlab/Project/";
    private static final String HEADS = "refs/heads/";
    private static final Pattern PROJECT_ID = Pattern.compile("gid://gitlab/Project/([1-9][0-9]{0,17})");
    private static final Pattern PIPELINE_ID = Pattern.compile("gid://gitlab/Ci::Pipeline/([1-9][0-9]{0,17})");
    private static final Pattern USER_ID = Pattern.compile("gid://gitlab/User/([1-9][0-9]{0,17})");
    private static final String PIPELINE_FIELDS =
            "fragment P on Pipeline{id status ref refPath sha source path createdAt updatedAt}";
    private static final String MERGE_REQUEST_FIELDS = "mergeRequests(iids:$iids,first:" + MERGE_REQUESTS + "){nodes{"
            + "iid state updatedAt diffHeadSha mergeStatusEnum commitCount detailedMergeStatus "
            + "resolvableDiscussionsCount resolvedDiscussionsCount "
            + "approvedBy(first:" + APPROVALS + "){nodes{id} pageInfo{hasNextPage}} headPipeline{...P project{id}}}}";

    // GraphQL and REST name a few statuses differently. Others, including those that GitLab is still computing until
    // someone reads the merge request itself, are left to REST.
    private static final Map<String, String> MERGE_STATUSES = Map.ofEntries(
            Map.entry("MERGEABLE", "mergeable"), Map.entry("CONFLICT", "conflict"), Map.entry("NEED_REBASE", "need_rebase"),
            Map.entry("CI_MUST_PASS", "ci_must_pass"), Map.entry("CI_STILL_RUNNING", "ci_still_running"),
            Map.entry("DISCUSSIONS_NOT_RESOLVED", "discussions_not_resolved"), Map.entry("DRAFT_STATUS", "draft_status"),
            Map.entry("NOT_APPROVED", "not_approved"), Map.entry("REQUESTED_CHANGES", "requested_changes"),
            Map.entry("BLOCKED_STATUS", "merge_request_blocked"));

    private final GitLabTransport transport;
    private final JsonMapper mapper;
    private final ObjectReader json;
    private final Clock clock;

    GitLabGroupedReads(GitLabTransport transport, JsonMapper mapper, ObjectReader json, Clock clock) {
        this.transport = transport;
        this.mapper = mapper;
        this.json = json;
        this.clock = clock;
    }

    /** GraphQL shows no head pipeline when the last one ran for an older commit. REST does: null means unknown here. */
    record MergeRequest(String state, Instant updatedAt, String sha, String conflictCheck, boolean withoutCommits,
                        String mergeStatus, int unresolvedDiscussions, Set<String> approvedBy, Pipeline headPipeline) {
        ConflictState conflict() {
            return withoutCommits ? ConflictState.UNKNOWN : GitLabPayload.conflict(conflictCheck, mergeStatus);
        }

        /** GitLab repeats an outdated conflict check only when someone reads the merge request itself. */
        boolean conflictOutdated() {
            return "opened".equals(state) && !"can_be_merged".equals(conflictCheck) && !"cannot_be_merged".equals(conflictCheck);
        }
    }

    /** A branch maps to null when GitLab reports no pipeline for its exact ref and SHA. */
    record Result(Map<String, MergeRequest> mergeRequests, Map<Branch, Pipeline> branches, Instant observedAt) {}

    /** Sends one request, for at most {@link #MERGE_REQUESTS} merge requests and {@link #BRANCHES} branches. */
    Result read(GitLabUrls urls, String projectId, List<String> iids, List<Branch> branches, String token,
                ForgeRequestGate gate) {
        var response = transport.post(urls.graphql(), token, request(projectId, iids, branches), gate, 200);
        if (response.status() != 200) throw GitLabErrors.remoteStatus(response.status());
        JsonNode project = project(response, projectId);
        URI site = site(GitLabPayload.text(project, "webUrl", true));
        Instant observedAt = clock.instant();
        var mergeRequests = new HashMap<String, MergeRequest>();
        if (!iids.isEmpty()) {
            JsonNode rows = nodes(project.get("mergeRequests"), MERGE_REQUESTS);
            gate.acceptedObjects(rows.size());
            for (JsonNode row : rows) {
                String iid = GitLabPayload.text(row, "iid", true);
                if (!iids.contains(iid)) throw GitLabErrors.invalidResponse();
                MergeRequest value = mergeRequest(row, site, observedAt, gate);
                if (value != null && mergeRequests.put(iid, value) != null) throw GitLabErrors.invalidResponse();
            }
        }
        var pipelines = new LinkedHashMap<Branch, Pipeline>();
        for (int index = 0; index < branches.size(); index++) {
            branch(project.get("b" + index), branches.get(index), projectId, site, observedAt, gate, pipelines);
        }
        return new Result(mergeRequests, pipelines, observedAt);
    }

    private byte[] request(String projectId, List<String> iids, List<Branch> branches) {
        // Refs come from repositories: they are sent as variables and never become part of the query.
        var variables = new LinkedHashMap<String, Object>();
        var declarations = new StringBuilder("$id:[ID!]");
        var fields = new StringBuilder("id webUrl");
        variables.put("id", List.of(PROJECT + projectId));
        if (!iids.isEmpty()) {
            declarations.append(",$iids:[String!]");
            fields.append(' ').append(MERGE_REQUEST_FIELDS);
            variables.put("iids", iids);
        }
        for (int index = 0; index < branches.size(); index++) {
            declarations.append(",$r%d:String,$s%d:String".formatted(index, index));
            fields.append(" b%d:pipelines(ref:$r%d,sha:$s%d,first:%d){nodes{...P} pageInfo{hasNextPage}}"
                    .formatted(index, index, index, PIPELINES));
            variables.put("r" + index, shortRef(branches.get(index)));
            variables.put("s" + index, branches.get(index).sha());
        }
        String query = "query(" + declarations + "){projects(ids:$id,first:1){nodes{" + fields + "}}} " + PIPELINE_FIELDS;
        try {
            return mapper.writeValueAsBytes(Map.of("query", query, "variables", variables));
        } catch (JacksonException exception) {
            throw GitLabErrors.invalidConfiguration();
        }
    }

    private JsonNode project(GitLabTransport.Response response, String projectId) {
        JsonNode root;
        try {
            root = json.readTree(response.body());
        } catch (JacksonException exception) {
            throw GitLabErrors.invalidResponse();
        }
        GitLabPayload.requireObject(root);
        // An error can come with partial data, which would look like a merge request without pipeline or approval.
        if (root.has("errors")) throw GitLabErrors.invalidResponse();
        JsonNode rows = nodes(root.path("data").path("projects"), 1);
        if (rows.isEmpty() || !(PROJECT + projectId).equals(GitLabPayload.text(rows.get(0), "id", true))) {
            throw GitLabErrors.invalidResponse();
        }
        return rows.get(0);
    }

    private MergeRequest mergeRequest(JsonNode row, URI site, Instant observedAt, ForgeRequestGate gate) {
        Integer resolvable = count(row, "resolvableDiscussionsCount");
        Integer resolved = count(row, "resolvedDiscussionsCount");
        JsonNode approvals = row.get("approvedBy");
        Instant updatedAt = GitLabPayload.instant(row, "updatedAt");
        String sha = GitLabPayload.text(row, "diffHeadSha", false);
        String state = GitLabPayload.text(row, "state", true).toLowerCase(Locale.ROOT);
        String mergeStatus = MERGE_STATUSES.get(Objects.requireNonNullElse(
                GitLabPayload.text(row, "detailedMergeStatus", false), ""));
        // These values have the same names in REST.
        String conflictCheck = Objects.requireNonNullElse(GitLabPayload.text(row, "mergeStatusEnum", false), "")
                .toLowerCase(Locale.ROOT);
        if ("opened".equals(state) && mergeStatus == null || resolvable == null || resolved == null || resolved > resolvable || updatedAt == null || sha == null
                || GitLabPayload.missing(approvals) || hasNextPage(approvals)) {
            return null;
        }
        var approvedBy = new LinkedHashSet<String>();
        JsonNode users = nodes(approvals, APPROVALS);
        gate.acceptedObjects(users.size());
        for (JsonNode user : users) {
            if (!approvedBy.add(id(user, USER_ID))) throw GitLabErrors.invalidResponse();
        }
        JsonNode head = row.get("headPipeline");
        Pipeline pipeline = null;
        if (!GitLabPayload.missing(head)) {
            gate.acceptedObjects(1);
            pipeline = pipeline(head, id(head.get("project"), PROJECT_ID), site, observedAt);
        }
        return new MergeRequest(state, updatedAt, sha, conflictCheck, Integer.valueOf(0).equals(count(row, "commitCount")),
                mergeStatus, resolvable - resolved, Set.copyOf(approvedBy), pipeline);
    }

    private void branch(JsonNode connection, Branch branch, String projectId, URI site, Instant observedAt,
                        ForgeRequestGate gate, Map<Branch, Pipeline> pipelines) {
        if (GitLabPayload.missing(connection)) return;
        JsonNode rows = nodes(connection, PIPELINES);
        gate.acceptedObjects(rows.size());
        long previousId = Long.MAX_VALUE;
        for (JsonNode row : rows) {
            Pipeline pipeline = pipeline(row, projectId, site, observedAt);
            long id = Long.parseLong(pipeline.key().id());
            if (id >= previousId || !shortRef(branch).equals(pipeline.ref())
                    || !branch.sha().equalsIgnoreCase(pipeline.sha())) {
                throw GitLabErrors.invalidResponse();
            }
            previousId = id;
            // The short ref may name both a branch and a tag. Only the full ref tells them apart.
            String refPath = GitLabPayload.text(row, "refPath", false);
            if (branch.ref().equals(refPath)) {
                pipelines.put(branch, pipeline);
                return;
            }
            if (refPath == null || !refPath.startsWith("refs/tags/")) return;
        }
        if (!hasNextPage(connection)) pipelines.put(branch, null);
    }

    private static Pipeline pipeline(JsonNode node, String projectId, URI site, Instant observedAt) {
        String path = GitLabPayload.text(node, "path", false);
        if (path != null && (!path.startsWith("/") || path.startsWith("//"))) throw GitLabErrors.invalidResponse();
        return new Pipeline(new PipelineKey(projectId, id(node, PIPELINE_ID)),
                GitLabPayload.text(node, "status", true).toLowerCase(Locale.ROOT), GitLabPayload.text(node, "ref", true),
                GitLabPayload.text(node, "sha", true), GitLabPayload.text(node, "source", false),
                path == null ? null : site.getScheme() + "://" + site.getRawAuthority() + path,
                GitLabPayload.instant(node, "createdAt"), GitLabPayload.instant(node, "updatedAt"), observedAt);
    }

    private static URI site(String webUrl) {
        try {
            URI site = URI.create(webUrl);
            if (site.getHost() != null && site.getRawUserInfo() == null
                    && ("https".equalsIgnoreCase(site.getScheme()) || "http".equalsIgnoreCase(site.getScheme()))) {
                return site;
            }
        } catch (IllegalArgumentException exception) {
            // Reported below.
        }
        throw GitLabErrors.invalidResponse();
    }

    private static JsonNode nodes(JsonNode connection, int limit) {
        GitLabPayload.requireObject(connection);
        JsonNode nodes = connection.get("nodes");
        if (nodes == null || !nodes.isArray() || nodes.size() > limit) throw GitLabErrors.invalidResponse();
        for (JsonNode node : nodes) GitLabPayload.requireObject(node);
        return nodes;
    }

    private static boolean hasNextPage(JsonNode connection) {
        GitLabPayload.requireObject(connection);
        JsonNode page = connection.get("pageInfo");
        GitLabPayload.requireObject(page);
        Boolean next = GitLabPayload.flag(page, "hasNextPage");
        if (next == null) throw GitLabErrors.invalidResponse();
        return next;
    }

    private static Integer count(JsonNode node, String name) {
        JsonNode field = node.get(name);
        if (GitLabPayload.missing(field)) return null;
        int value = field.isIntegralNumber() ? field.intValueOpt().orElse(-1) : -1;
        if (value < 0) throw GitLabErrors.invalidResponse();
        return value;
    }

    private static String id(JsonNode node, Pattern type) {
        GitLabPayload.requireObject(node);
        var matcher = type.matcher(GitLabPayload.text(node, "id", true));
        if (!matcher.matches()) throw GitLabErrors.invalidResponse();
        return matcher.group(1);
    }

    static String shortRef(Branch branch) {
        return branch.ref().substring(HEADS.length());
    }

    /**
     * Whether to read with REST after this failure. A slow or failing GraphQL endpoint must not keep a project from being
     * refreshed: if GitLab itself is in trouble, the next REST request ends the refresh with the same error.
     */
    static boolean unavailable(ForgeException failure) {
        return switch (failure.getCode()) {
            case "gitlab_unauthorized", "gitlab_forbidden", "gitlab_not_found", "gitlab_request_rejected",
                    "gitlab_redirect", "gitlab_invalid_response", "gitlab_timeout", "gitlab_unavailable",
                    "gitlab_transport_failed" -> true;
            default -> false;
        };
    }
}
