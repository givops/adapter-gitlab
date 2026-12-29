package io.givops.forge.gitlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.givops.forge.model.ForgeModels.CiState;
import io.givops.forge.model.ForgeModels.ConflictState;
import io.givops.catalog.ForgeProvider;
import io.givops.forge.config.ForgeProperties;
import io.givops.forge.gitlab.GitLabProperties.Hosting;
import io.givops.forge.gitlab.GitLabProperties.Instance;
import io.givops.forge.gitlab.GitLabTestFixture.Gate;
import io.givops.forge.gitlab.GitLabTestFixture.Reply;
import io.givops.forge.model.ForgeConnectionSettings;
import io.givops.forge.model.ForgeException;
import io.givops.forge.model.ForgeModels.Branch;
import io.givops.forge.model.ForgeModels.CachedAssociations;
import io.givops.forge.model.ForgeModels.CapabilityState;
import io.givops.forge.model.ForgeModels.ChangeRequest;
import io.givops.forge.model.ForgeModels.ChangeRequestKey;
import io.givops.forge.model.ForgeModels.PipelineKey;
import io.givops.forge.model.ForgeModels.RefreshInput;
import io.givops.forge.model.ForgeModels.Selection;
import io.givops.forge.model.ForgeModels.Settings;
import io.givops.forge.model.ForgeModels.Source;
import io.givops.forge.model.ForgeModels.Snapshot;
import io.givops.forge.port.ForgeAdapter.Access;
import io.givops.forge.port.ForgeRequestGate;
import java.util.stream.IntStream;
import java.util.stream.Collectors;
import java.util.regex.Pattern;
import java.util.function.Function;
import java.util.concurrent.Flow;
import java.util.ArrayList;
import java.nio.ByteBuffer;
import java.net.http.HttpResponse;
import java.net.http.HttpRequest;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GitLabAdapterTest {
    private static final String HOST = "https://git.example.test";
    private static final URI BASE = URI.create(HOST + "/git/");
    private static final String API = "/git/api/v4";
    private static final String PROJECT = API + "/projects/team%2Fservice";
    private static final String SHA = "a".repeat(40);
    private static final String OTHER_SHA = "b".repeat(40);
    private static final String TOKEN = "synthetic-test-token";
    private static final String METADATA_17 = "{\"version\":\"17.0.0-ee\",\"enterprise\":true}";
    private static final Instant NOW = Instant.parse("2026-11-07T08:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID REPOSITORY_ID = UUID.randomUUID();
    private static final UUID FORGE_ID = UUID.randomUUID();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void readsAllStatesAcrossPagesAndKeepsExactBranchAndCanonicalMrPipelinesDistinct(boolean authenticated) {
        String token = authenticated ? TOKEN : null;
        String draft = """
                ,"draft":true,"source_project_id":25,"target_project_id":10,
                "labels":["promotion","release::production"],"author":{"id":8,"username":"dev"},
                "assignees":[{"id":9}],"reviewers":[{"id":12,"name":"Reviewer"}]
                """;
        var fixture = new GitLabTestFixture(request -> {
            assertThat(request.headers().firstValue("PRIVATE-TOKEN").orElse(null)).isEqualTo(token);
            assertThat(request.headers().firstValue("Authorization")).isEmpty();
            String path = request.uri().getRawPath();
            String query = request.uri().getRawQuery();
            if (path.equals(API + "/metadata")) {
                return authenticated ? new Reply(METADATA_17) : new Reply(401, Map.of(), "Unauthorized");
            }
            if (path.equals("/git/api/graphql") && authenticated) {
                return new Reply(404, Map.of(), "Not available");
            }
            if (path.equals(PROJECT + "/merge_requests")) {
                assertThat(query).contains("state=opened");
                if (query.endsWith("page=1")) {
                    return next("[" + mr(10, 1, "opened", "Current draft", draft) + "]",
                            HOST + PROJECT + "/merge_requests?state=opened&per_page=100&page=2");
                }
                return new Reply("[" + mr(10, 2, "opened", "Second", ",\"head_pipeline\":"
                        + pipeline(25, 123, "refs/merge-requests/2/head", SHA)) + "]");
            }
            if (path.equals(PROJECT + "/repository/commits/" + SHA + "/merge_requests")) {
                assertThat(query).doesNotContain("state=");
                if (query.endsWith("page=1")) {
                    return new Reply(200, Map.of("X-Next-Page", List.of("2")), "["
                            + mr(10, 1, "closed", "Conflicting history", "")
                            + "," + mr(25, 1, "merged", "Fork merge", ",\"squash_commit_sha\":\"" + SHA + "\"") + "]");
                }
                return new Reply("[" + mr(30, 7, "locked", "Other project", ",\"head_pipeline\":null") + "]");
            }
            if (path.equals(PROJECT + "/repository/commits/" + OTHER_SHA + "/merge_requests")) {
                return new Reply("[]");
            }
            if (path.equals(API + "/projects/10/merge_requests/1")) {
                return new Reply(mr(10, 1, "opened", "Current draft",
                        draft + ",\"detailed_merge_status\":\"discussions_not_resolved\",\"sha\":\"" + SHA + "\",\"head_pipeline\":"
                                + pipeline(25, 21, "refs/merge-requests/1/merge", OTHER_SHA)));
            }
            if (path.equals(API + "/projects/25/merge_requests/1")) {
                return new Reply(mr(25, 1, "merged", "Fork merge",
                        ",\"squash_commit_sha\":\"" + SHA + "\",\"head_pipeline\":null"));
            }
            if (path.equals(PROJECT + "/pipelines")) {
                assertThat(query).contains("order_by=id", "sort=desc", "per_page=20", "page=1");
                if (query.contains("ref=release%2Fstable%2Bbuild")) {
                    assertThat(query).contains("sha=" + SHA);
                    return next("[" + pipeline(10, 55, "release/stable+build", SHA) + "]",
                            HOST + PROJECT + "/pipelines?page=2");
                }
                assertThat(query).contains("ref=old", "sha=" + OTHER_SHA);
                return new Reply("[]");
            }
            if (path.equals(PROJECT + "/pipelines/55")) {
                return new Reply(pipelineDetail(10, 55, "release/stable+build", SHA, false));
            }
            if (path.equals(API + "/projects/10/merge_requests/1/discussions")) {
                if (query.endsWith("page=1")) {
                    return new Reply(200, Map.of("X-Next-Page", List.of("2")), """
                            [{"id":"first","individual_note":false,"notes":[
                              {"system":false,"resolvable":true,"resolved":false},
                              {"system":false,"resolvable":true,"resolved":false}]},
                             {"id":"resolved","individual_note":false,"notes":[
                              {"system":false,"resolvable":true,"resolved":true}]}]
                            """);
                }
                return new Reply("""
                        [{"id":"second","individual_note":false,"notes":[
                           {"system":false,"resolvable":true,"resolved":false}]},
                         {"id":"system","individual_note":false,"notes":[{"system":true}]},
                         {"id":"comment","individual_note":true,"notes":[
                           {"system":false,"resolvable":true,"resolved":false}]}]
                        """);
            }
            if (path.equals(API + "/projects/10/merge_requests/1/approvals")) {
                return new Reply("{\"approved_by\":[{\"user\":{\"id\":12}}]}");
            }
            if (path.equals(API + "/projects/10/merge_requests/2/discussions")) {
                return new Reply(403, Map.of(), "Forbidden");
            }
            if (path.equals(API + "/projects/10/merge_requests/2/approvals")) {
                return new Reply(404, Map.of(), "Unavailable");
            }
            throw new AssertionError("Unexpected request: " + request.uri());
        });
        var gate = new Gate();
        var adapter = authenticated ? adapter(fixture) : adapter(fixture, 20, Map.of());
        var snapshot = adapter.read(input(BASE, true, List.of(SHA, OTHER_SHA),
                List.of(new Branch("refs/heads/release/stable+build", SHA),
                        new Branch("refs/heads/old", OTHER_SHA)), Map.of()), gate);

        assertThat(snapshot.capabilities().version()).isEqualTo(authenticated ? "17.0.0-ee" : null);
        assertThat(snapshot.capabilities().edition()).isEqualTo(authenticated ? "EE" : "UNKNOWN");
        assertThat(snapshot.capabilities().hosting())
                .isEqualTo(authenticated ? Hosting.SELF_MANAGED.name() : Hosting.UNKNOWN.name());
        assertThat(snapshot.capabilities().operations().get("metadata").state())
                .isEqualTo(authenticated ? CapabilityState.AVAILABLE : CapabilityState.FORBIDDEN);
        assertThat(snapshot.capabilities().tier()).isEqualTo("UNKNOWN");
        assertThat(snapshot.changeRequests()).extracting(ChangeRequest::key)
                .containsExactly(new ChangeRequestKey("10", "1"), new ChangeRequestKey("10", "2"), new ChangeRequestKey("25", "1"), new ChangeRequestKey("30", "7"));
        var open = snapshot.changeRequests().getFirst();
        assertThat(open.state()).isEqualTo("opened");
        assertThat(open.title()).isEqualTo("Current draft");
        assertThat(open.draft()).isTrue();
        assertThat(open.labels()).containsExactly("promotion", "release::production");
        assertThat(open.author().username()).isEqualTo("dev");
        assertThat(open.assignees()).hasSize(1);
        assertThat(open.reviewers()).hasSize(1);
        assertThat(open.headPipeline().key()).isEqualTo(new PipelineKey("25", "21"));
        assertThat(open.sha()).isEqualTo(SHA);
        assertThat(open.headPipeline().sha()).isEqualTo(OTHER_SHA);
        assertThat(open.headPipeline().status()).isEqualTo("provider_future_status");
        assertThat(open.taskSignals()).satisfies(signals -> {
            assertThat(signals.unresolvedDiscussionCount()).isEqualTo(2);
            assertThat(signals.approvalsKnown()).isTrue();
            assertThat(signals.approvedProviderIds()).containsExactly("12");
            assertThat(signals.mergeStatus()).isEqualTo("discussions_not_resolved");
        });
        assertThat(snapshot.changeRequests().get(1).headPipeline().key()).isEqualTo(new PipelineKey("25", "123"));
        assertThat(snapshot.changeRequests().get(1).taskSignals()).satisfies(signals -> {
            assertThat(signals.unresolvedDiscussionCount()).isNull();
            assertThat(signals.approvalsKnown()).isFalse();
        });
        assertThat(snapshot.changeRequests().get(2).taskSignals()).isNull();
        assertThat(snapshot.changeRequests().get(2).squashCommitSha()).isEqualTo(SHA);
        assertThat(snapshot.associations().getFirst().changeRequests())
                .containsExactly(new ChangeRequestKey("10", "1"), new ChangeRequestKey("25", "1"), new ChangeRequestKey("30", "7"));
        assertThat(snapshot.associations().getLast().changeRequests()).isEmpty();
        assertThat(snapshot.branchPipelines().getFirst().pipeline().key()).isEqualTo(new PipelineKey("10", "55"));
        assertThat(snapshot.branchPipelines().getLast().pipeline()).isNull();
        assertThat(fixture.requests).hasSize(authenticated ? 17 : 16);
        assertThat(gate.requests).isEqualTo(fixture.requests.size());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t "})
    void preservesConfiguredHostingWhenTheTokenIsAbsent(String token) {
        var fixture = metadataFixture(new Reply(METADATA_17));
        var adapter = adapter(fixture, 20, Map.of("example", new Instance(token, Hosting.DEDICATED)));
        var snapshot = adapter.read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate());

        assertThat(snapshot.capabilities().hosting()).isEqualTo(Hosting.DEDICATED.name());
        assertThat(fixture.requests).hasSize(2).allSatisfy(request -> {
            assertThat(request.headers().firstValue("PRIVATE-TOKEN")).isEmpty();
            assertThat(request.headers().firstValue("Authorization")).isEmpty();
        });
    }

    @Test
    void reusesCachedObservationsAndNeverReadsOutsideSelectedHistory() {
        var old = NOW.minusSeconds(30);
        var stale = GitLabPayload.changeRequest(JSON.readTree(mr(10, 1, "closed", "Cached", "")), old);
        var historical = GitLabPayload.changeRequest(JSON.readTree(mr(10, 2, "merged", "Historical", "")), old);
        var fixture = new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata" -> new Reply(METADATA_17);
            case PROJECT + "/merge_requests" -> new Reply("[" + mr(10, 1, "opened", "Fresh",
                    ",\"head_pipeline\":" + pipeline(10, 3, "main", SHA)) + "]");
            case API + "/projects/10/merge_requests/1/discussions" -> new Reply("[]");
            case API + "/projects/10/merge_requests/1/approvals" -> new Reply("{\"approved_by\":[]}");
            default -> throw new AssertionError("Unexpected remote lookup");
        });
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(SHA), List.of(), Map.of(
                SHA, new CachedAssociations(List.of(stale, historical), old),
                OTHER_SHA, new CachedAssociations(List.of(stale), old))), new Gate());

        assertThat(snapshot.associations()).singleElement().satisfies(association -> {
            assertThat(association.sha()).isEqualTo(SHA);
            assertThat(association.observedAt()).isEqualTo(old);
        });
        assertThat(snapshot.changeRequests()).extracting(ChangeRequest::title).containsExactly("Fresh", "Historical");
        assertThat(snapshot.changeRequests().getLast().observedAt()).isEqualTo(old);
        assertThat(snapshot.capabilities().operations().get("commitAssociations").state())
                .isEqualTo(CapabilityState.UNKNOWN);
        assertThat(fixture.requests).hasSize(4);
        assertThat(snapshot.changeRequests().getFirst().taskSignals()).satisfies(signals -> {
            assertThat(signals.unresolvedDiscussionCount()).isZero();
            assertThat(signals.approvalsKnown()).isTrue();
            assertThat(signals.approvedProviderIds()).isEmpty();
        });
    }

    @Test
    void refusesToTreatMissingResolutionEvidenceAsZeroThreads() {
        var fixture = new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata" -> new Reply(METADATA_17);
            case PROJECT + "/merge_requests" ->
                    new Reply("[" + mr(10, 1, "opened", "Observed MR", ",\"head_pipeline\":null") + "]");
            case API + "/projects/10/merge_requests/1/discussions" -> new Reply("""
                    [{"id":"unknown","individual_note":false,"notes":[{"system":false,"resolved":false}]}]
                    """);
            default -> throw new AssertionError("Unexpected request");
        });
        assertCode(() -> adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()),
                "gitlab_invalid_response");
    }

    @ParameterizedTest
    @MethodSource("requiredAccessFailures")
    void rejectsAnonymousAccessFailuresOnRequiredEndpoints(String failedPath, int status, String code) {
        var replies = Map.of(
                API + "/metadata", new Reply(401, Map.of(), "Unauthorized"),
                PROJECT + "/merge_requests", new Reply("[" + mr(10, 1, "opened", "Current", "") + "]"),
                PROJECT + "/repository/commits/" + SHA + "/merge_requests", new Reply("[]"),
                API + "/projects/10/merge_requests/1", new Reply(mr(10, 1, "opened", "Current", ",\"head_pipeline\":null")),
                PROJECT + "/pipelines", new Reply("[" + pipeline(10, 55, "main", SHA) + "]"));
        var fixture = new GitLabTestFixture(request -> {
            String path = request.uri().getRawPath();
            if (path.equals(failedPath)) {
                return new Reply(status, Map.of(), TOKEN);
            }
            assertThat(replies).containsKey(path);
            return replies.get(path);
        });
        var input = input(BASE, true, List.of(SHA), List.of(new Branch("refs/heads/main", SHA)), Map.of());
        assertThatThrownBy(() -> adapter(fixture, 20, Map.of()).read(input, new Gate()))
                .isInstanceOfSatisfying(ForgeException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(code);
                    assertThat(error.getMessage()).doesNotContain(TOKEN, HOST);
                    assertThat(error.getCause()).isNull();
                });
        assertThat(fixture.requests).extracting(request -> request.uri().getRawPath())
                .doesNotHaveDuplicates().last().isEqualTo(failedPath);
    }

    private static Stream<Arguments> requiredAccessFailures() {
        return Stream.of(PROJECT + "/merge_requests", PROJECT + "/repository/commits/" + SHA + "/merge_requests",
                API + "/projects/10/merge_requests/1", PROJECT + "/pipelines", PROJECT + "/pipelines/55")
                .flatMap(path -> Stream.of(Arguments.of(path, 401, "gitlab_unauthorized"),
                        Arguments.of(path, 403, "gitlab_forbidden")));
    }

    @Test
    void rejectsInvalidConfiguredTokenBeforeOutboundAdmission() {
        var fixture = metadataFixture(new Reply(METADATA_17));
        var adapter = adapter(fixture, 20, Map.of("example", new Instance(TOKEN + "\ninvalid", Hosting.SELF_MANAGED)));
        var gate = new Gate();
        assertCode(() -> adapter.read(input(BASE, true, List.of(), List.of(), Map.of()), gate),
                "gitlab_configuration_invalid");
        assertThat(fixture.requests).isEmpty();
        assertThat(gate.requests).isZero();
    }

    @Test
    void newerInstancePlanAddsEvidenceWithoutChangingReadsOrResults() {
        var baseline = licenseFixture(METADATA_17);
        var newer = licenseFixture("""
                {"version":"19.6.0-ee","enterprise":true,"plan":"premium"}
                """);
        var namespace = licenseFixture("""
                {"version":"19.6.0-ee","enterprise":true,"plan":null}
                """);
        var input = input(BASE, true, List.of(), List.of(), Map.of());
        var older = adapter(baseline).read(input, new Gate());
        var licensed = adapter(newer).read(input, new Gate());
        var unknown = adapter(namespace).read(input, new Gate());
        assertThat(licensed.capabilities().tier()).isEqualTo("premium");
        assertThat(licensed.capabilities().operations().get("instanceLicensePlan").evidence())
                .isEqualTo("metadata_instance_plan");
        assertThat(unknown.capabilities().tier()).isEqualTo("UNKNOWN");
        assertThat(older.changeRequests()).isEqualTo(licensed.changeRequests()).isEqualTo(unknown.changeRequests());
        assertThat(older.changeRequests()).extracting(ChangeRequest::key).containsExactly(new ChangeRequestKey("10", "3"));
        assertThat(older.associations()).isEqualTo(licensed.associations()).isEqualTo(unknown.associations());
        assertThat(baseline.requests).extracting(request -> request.uri())
                .containsExactlyElementsOf(newer.requests.stream().map(request -> request.uri()).toList());
    }

    @ParameterizedTest
    @CsvSource({"401,FORBIDDEN", "403,FORBIDDEN", "404,UNKNOWN", "429,TEMPORARILY_UNAVAILABLE",
            "503,TEMPORARILY_UNAVAILABLE"})
    void unavailableOptionalMetadataDoesNotClaimUnsupported(int status, CapabilityState expected) {
        var fixture = metadataFixture(new Reply(status, Map.of(), "Untrusted provider error body"));
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate());
        assertThat(snapshot.capabilities().operations().get("metadata").state()).isEqualTo(expected);
        assertThat(snapshot.capabilities().version()).isNull();
        assertThat(snapshot.capabilities().tier()).isEqualTo("UNKNOWN");
        assertThat(fixture.requests).hasSize(status == 404 ? 3 : 2);
    }

    @ParameterizedTest
    @CsvSource({"401,gitlab_unauthorized", "403,gitlab_forbidden", "404,gitlab_not_found",
            "429,gitlab_rate_limited", "503,gitlab_unavailable", "302,gitlab_redirect"})
    void requiredRequestFailuresAreSanitizedAndNeverReturnedAsEmpty(int status, String code) {
        var fixture = new GitLabTestFixture(request -> request.uri().getRawPath().endsWith("/metadata")
                ? new Reply(METADATA_17)
                : new Reply(status, Map.of("Location", List.of("https://other.example/" + TOKEN)), TOKEN));
        assertThatThrownBy(() -> adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()))
                .isInstanceOfSatisfying(ForgeException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(code);
                    assertThat(error.getMessage()).doesNotContain(TOKEN, "other.example", HOST);
                    assertThat(error.getCause()).isNull();
                });
        assertThat(fixture.requests).hasSize(2).allSatisfy(request ->
                assertThat(request.headers().firstValue("PRIVATE-TOKEN")).contains(TOKEN));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[] {}", "[null]", "[{\"project_id\":10,\"iid\":1}]", "broken"})
    void malformedRequiredCollectionFails(String body) {
        var fixture = new GitLabTestFixture(request -> request.uri().getRawPath().endsWith("/metadata")
                ? new Reply(METADATA_17) : new Reply(body));
        assertCode(() -> adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()),
                "gitlab_invalid_response");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://other.example/git/api/v4/projects/team%2Fservice/merge_requests?page=2",
            "https://git.example.test:8443/git/api/v4/projects/team%2Fservice/merge_requests?page=2",
            "https://user@git.example.test/git/api/v4/projects/team%2Fservice/merge_requests?page=2",
            "/git/api/v4/projects/team%2Fservice/pipelines?page=2",
            "/git/api/v4/projects/team/service/merge_requests?page=2",
            "/git/api/v4/projects/team%2Fservice/../team%2Fservice/merge_requests?page=2",
            "?page=2&state=all",
            "?page=3",
            "?page=1"
    })
    void rejectsUntrustedOrAmbiguousNextLinksWithoutSendingCredentials(String link) {
        var fixture = new GitLabTestFixture(request -> request.uri().getRawPath().endsWith("/metadata")
                ? new Reply(METADATA_17) : next("[" + mr(10, 1, "opened", "First", "") + "]", link));
        assertCode(() -> adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()),
                "gitlab_invalid_pagination");
        assertThat(fixture.requests).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://git.example.test/git", "https://git.example.test/git%2Fprefix",
            "https://git.example.test/git%5Cprefix", "https://git.example.test/%252e%252e",
            "https://git.example.test/git/../prefix", "https://git.example.test/git//prefix",
            "https://git.example.test/git?x=1", "https://user@git.example.test/git"})
    void rejectsInvalidConfiguredBaseBeforeOutboundAdmission(String base) {
        var fixture = metadataFixture(new Reply(METADATA_17));
        var gate = new Gate();
        assertCode(() -> adapter(fixture).read(input(URI.create(base), true, List.of(), List.of(), Map.of()), gate),
                "gitlab_configuration_invalid");
        assertThat(fixture.requests).isEmpty();
        assertThat(gate.requests).isZero();
    }

    @Test
    void disabledAndDeniedAdmissionMakeNoRequests() {
        var fixture = metadataFixture(new Reply(METADATA_17));
        var adapter = adapter(fixture);
        assertCode(() -> adapter.read(input(BASE, false, List.of(), List.of(), Map.of()), new Gate()), "forge_disabled");
        var gate = new Gate() {
            @Override
            public Duration beforeRequest() {
                throw GitLabErrors.budgetExceeded();
            }
        };
        assertCode(() -> adapter.read(input(BASE, true, List.of(), List.of(), Map.of()), gate), "forge_budget_exhausted");
        assertThat(fixture.requests).isEmpty();
    }

    @Test
    void pageLimitDoesNotPublishAnIncompleteCollection() {
        var fixture = new GitLabTestFixture(request -> request.uri().getRawPath().endsWith("/metadata")
                ? new Reply(METADATA_17) : next("[" + mr(10, 1, "opened", "First", "") + "]", "?page=2"));
        assertCode(() -> adapter(fixture, 1).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()),
                "forge_budget_exhausted");
        assertThat(fixture.requests).hasSize(2);
    }

    @Test
    void exactPipelineReadUsesOnlyScopedPipelineEndpointsAndObservesCompleteTagOnlyAbsence() {
        var fixture = new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case PROJECT + "/pipelines" -> {
                assertThat(request.uri().getQuery()).contains("ref=release/next", "sha=" + OTHER_SHA);
                yield new Reply("[" + pipeline(10, 22, "release/next", OTHER_SHA) + "]");
            }
            case PROJECT + "/pipelines/22" -> new Reply(pipelineDetail(10, 22, "release/next", OTHER_SHA, true));
            default -> throw new AssertionError("Unexpected request: " + request.uri());
        });
        var limits = new ForgeProperties(Duration.ofSeconds(120), Duration.ofSeconds(10),
                300, 20, 2_097_152, 16_777_216, 500, 200, 5000, 10000, 4,
                Duration.ofMinutes(5), Duration.ofMinutes(15), 50);
        var adapter = new GitLabAdapter(limits, new GitLabTransport(fixture.client, limits.maxResponseBytes()), JSON,
                Clock.fixed(NOW, ZoneOffset.UTC));
        var input = input(BASE, true, List.of(), List.of(), Map.of());
        var observed = adapter.readBranchPipeline(input.source(), input.settings(),
                new Branch("refs/heads/release/next", OTHER_SHA), new Gate(),
                new Access(TOKEN, ForgeConnectionSettings.Hosting.SELF_MANAGED));

        assertThat(observed.sha()).isEqualTo(OTHER_SHA);
        assertThat(observed.pipeline()).isNull();
        assertThat(observed.pipelineCoverage().state().name()).isEqualTo("OBSERVED");
        assertThat(fixture.requests).hasSize(2);
    }

    @Test
    void rejectsPipelineForAChangedBranchHead() {
        var fixture = new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata" -> new Reply(METADATA_17);
            case PROJECT + "/merge_requests" -> new Reply("[]");
            case PROJECT + "/pipelines" -> new Reply("[" + pipeline(10, 1, "main", OTHER_SHA) + "]");
            default -> throw new AssertionError("Unexpected request");
        });
        assertCode(() -> adapter(fixture).read(input(BASE, true, List.of(),
                List.of(new Branch("refs/heads/main", SHA)), Map.of()), new Gate()), "gitlab_invalid_response");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tagPipelinesDoNotStandInForBranchPipelinesWithSameRefAndSha(boolean allTags) {
        var fixture = new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata" -> new Reply(METADATA_17);
            case PROJECT + "/merge_requests" -> new Reply("[]");
            case PROJECT + "/pipelines" -> {
                assertThat(request.uri().getRawQuery()).contains("ref=main", "sha=" + SHA);
                if (request.uri().getRawQuery().endsWith("page=1")) {
                    yield next("[" + pipeline(10, 22, "main", SHA) + "]", "?page=2");
                }
                yield new Reply("[" + pipeline(10, 21, "main", SHA) + "]");
            }
            case PROJECT + "/pipelines/22" -> new Reply(pipelineDetail(10, 22, "main", SHA, true));
            case PROJECT + "/pipelines/21" -> new Reply(pipelineDetail(10, 21, "main", SHA, allTags));
            default -> throw new AssertionError("Unexpected request");
        });
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(),
                List.of(new Branch("refs/heads/main", SHA)), Map.of()), new Gate());
        var result = snapshot.branchPipelines().getFirst().pipeline();
        if (allTags) {
            assertThat(result).isNull();
        } else {
            assertThat(result.key()).isEqualTo(new PipelineKey("10", "21"));
        }
        assertThat(fixture.requests).hasSize(6);
    }

    @Test
    void branchCandidateMustBeVerifiedByMatchingDetailWithTagFlag() {
        var fixture = new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata" -> new Reply(METADATA_17);
            case PROJECT + "/merge_requests" -> new Reply("[]");
            case PROJECT + "/pipelines" -> new Reply("[" + pipeline(10, 22, "main", SHA) + "]");
            case PROJECT + "/pipelines/22" -> new Reply(pipeline(10, 22, "main", SHA));
            default -> throw new AssertionError("Unexpected request");
        });
        assertCode(() -> adapter(fixture).read(input(BASE, true, List.of(),
                List.of(new Branch("refs/heads/main", SHA)), Map.of()), new Gate()), "gitlab_invalid_response");
    }

    @Test
    void detailCanObserveAnMrClosingAndAnExplicitlyAbsentHeadPipeline() {
        var fixture = new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata" -> new Reply(METADATA_17);
            case PROJECT + "/merge_requests" -> new Reply("[" + mr(10, 1, "opened", "Open", "") + "]");
            case API + "/projects/10/merge_requests/1" ->
                    new Reply(mr(10, 1, "closed", "Recently closed", ",\"head_pipeline\":null"));
            default -> throw new AssertionError("Unexpected request");
        });
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate());
        assertThat(snapshot.changeRequests()).singleElement().satisfies(mr -> {
            assertThat(mr.state()).isEqualTo("closed");
            assertThat(mr.headPipeline()).isNull();
        });
        assertThat(fixture.requests).hasSize(3);
    }

    @ParameterizedTest
    @CsvSource({"10,1,''", "25,1,',\"head_pipeline\":null'", "10,2,',\"head_pipeline\":null'"})
    void detailMustExposeHeadPipelineForTheRequestedMr(long project, long iid, String additionalFields) {
        var fixture = new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata" -> new Reply(METADATA_17);
            case PROJECT + "/merge_requests" -> new Reply("[" + mr(10, 1, "opened", "Open", "") + "]");
            case API + "/projects/10/merge_requests/1" ->
                    new Reply(mr(project, iid, "opened", "Detail", additionalFields));
            default -> throw new AssertionError("Unexpected request");
        });
        assertCode(() -> adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()),
                "gitlab_invalid_response");
    }

    @Test
    void readsManyMergeRequestsAndBranchesWithOneGroupedRequest() {
        var graphql = new ArrayList<JsonNode>();
        // GitLab may serve the list from a cache that still holds an older merge status.
        var fixture = groupedFixture("[" + listed(1, "opened", "ci_still_running") + "," + listed(2, "opened", "mergeable") + "]",
                graphql, body -> new Reply(grouped(
                        groupedMr(1, "opened", 3, 1, "{\"id\":\"gid://gitlab/User/12\"}", groupedPipeline(21, "refs/merge-requests/1/head",
                                "refs/merge-requests/1/head", "FAILED", true))
                                + "," + groupedMr(2, "opened", 0, 0, "", groupedPipeline(22, "main", "refs/heads/main", "SUCCESS", true))
                                        .replace("MERGEABLE", "BLOCKED_STATUS"),
                        groupedBranch(0, false, groupedPipeline(56, "main", "refs/tags/main", "SUCCESS", false),
                                groupedPipeline(55, "main", "refs/heads/main", "WAITING_FOR_RESOURCE", false))
                                + groupedBranch(1, false))), Map.of());
        var gate = new Gate();
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(), List.of(new Branch("refs/heads/main", SHA),
                new Branch("refs/heads/old", OTHER_SHA)), Map.of()), gate);

        assertThat(paths(fixture)).containsExactly(API + "/metadata", PROJECT + "/merge_requests", "/git/api/graphql");
        assertThat(gate.requests).isEqualTo(3);
        var request = fixture.requests.getLast();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.headers().firstValue("PRIVATE-TOKEN")).contains(TOKEN);
        assertThat(graphql).singleElement().satisfies(body -> {
            assertThat(body.path("query").stringValue()).contains("mergeStatusEnum commitCount")
                    .doesNotContain("main").doesNotContain("old").doesNotContain("mutation");
            assertThat(body.path("variables").path("id").get(0).stringValue()).isEqualTo("gid://gitlab/Project/10");
            assertThat(body.path("variables").path("r0").stringValue()).isEqualTo("main");
            assertThat(body.path("variables").path("s1").stringValue()).isEqualTo(OTHER_SHA);
        });
        var first = snapshot.changeRequests().getFirst();
        assertThat(first.title()).isEqualTo("Listed 1");
        assertThat(first.headPipeline()).satisfies(pipeline -> {
            assertThat(pipeline.key()).isEqualTo(new PipelineKey("10", "21"));
            assertThat(pipeline.status()).isEqualTo("failed");
            assertThat(pipeline.webUrl()).isEqualTo(HOST + "/git/team/service/-/pipelines/21");
            assertThat(pipeline.createdAt()).isEqualTo("2026-11-07T07:00:00Z");
        });
        assertThat(first.taskSignals()).satisfies(signals -> {
            assertThat(signals.unresolvedDiscussionCount()).isEqualTo(2);
            assertThat(signals.approvalsKnown()).isTrue();
            assertThat(signals.approvedProviderIds()).containsExactly("12");
            assertThat(signals.mergeStatus()).isEqualTo("mergeable");
            assertThat(signals.ciSummary().state()).isEqualTo(CiState.FAILED);
        });
        var second = snapshot.changeRequests().getLast();
        assertThat(second.headPipeline().key().id()).isEqualTo("22");
        assertThat(second.taskSignals().mergeStatus()).isEqualTo("merge_request_blocked");
        assertThat(second.taskSignals().unresolvedDiscussionCount()).isZero();
        assertThat(second.taskSignals().approvalsKnown()).isTrue();
        assertThat(snapshot.branchPipelines().getFirst().pipeline().key()).isEqualTo(new PipelineKey("10", "55"));
        assertThat(snapshot.branchPipelines().getFirst().pipeline().status()).isEqualTo("waiting_for_resource");
        assertThat(snapshot.branchPipelines().getLast().pipeline()).isNull();
        assertThat(snapshot.capabilities().operations().get("branchPipelines").state()).isEqualTo(CapabilityState.AVAILABLE);
    }

    @Test
    void splitsLargeProjectsIntoBoundedGroupedRequests() {
        var graphql = new ArrayList<JsonNode>();
        String rows = IntStream.rangeClosed(1, 51).mapToObj(iid -> listed(iid, "opened", "mergeable")).collect(Collectors.joining(","));
        var fixture = groupedFixture("[" + rows + "]", graphql, body -> {
            var mergeRequests = new ArrayList<String>();
            for (JsonNode iid : body.path("variables").path("iids")) {
                mergeRequests.add(groupedMr(Integer.parseInt(iid.stringValue()), "opened", 0, 0, "",
                        groupedPipeline(7, "main", "refs/heads/main", "SUCCESS", true)));
            }
            var branches = new StringBuilder();
            for (int index = 0; body.path("variables").has("r" + index); index++) branches.append(groupedBranch(index, false));
            return new Reply(grouped(mergeRequests.isEmpty() ? null : String.join(",", mergeRequests), branches.toString()));
        }, Map.of());
        var branches = IntStream.range(0, 17).mapToObj(index -> new Branch("refs/heads/b" + index, SHA)).toList();
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(), branches, Map.of()), new Gate());

        assertThat(graphql).extracting(body -> body.path("variables").path("iids").size()).containsExactly(50, 1, 0);
        assertThat(graphql).extracting(body -> body.path("variables").has("r7")).containsExactly(true, true, false);
        assertThat(graphql.getLast().path("query").stringValue()).doesNotContain("mergeRequests").doesNotContain("$iids");
        assertThat(fixture.requests).hasSize(5);
        assertThat(snapshot.changeRequests()).hasSize(51).allSatisfy(change -> assertThat(change.headPipeline()).isNotNull());
        assertThat(snapshot.branchPipelines()).hasSize(17);
    }

    @ParameterizedTest
    @ValueSource(strings = {"400", "401", "403", "404", "302", "408", "503", "errors", "errors with data", "no project", "other project", "malformed"})
    void readsWithRestWhenGroupedReadsAreUnavailable(String failure) {
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + "]",
                new ArrayList<>(), body -> switch (failure) {
                    case "errors" -> new Reply("{\"errors\":[{\"message\":\"Field is unknown\"}],\"data\":{\"projects\":null}}");
                    case "errors with data" -> new Reply(grouped(groupedMr(1, "opened", 0, 0, "",
                            groupedPipeline(99, "main", "refs/heads/main", "SUCCESS", true)) + "," + groupedMr(2, "opened", 0, 0, "", "null"), "").replaceFirst("\\{", "{\"errors\":[{\"message\":\"Timeout\"}],"));
                    case "no project" -> new Reply("{\"data\":{\"projects\":{\"nodes\":[]}}}");
                    case "other project" -> new Reply(grouped(groupedMr(1, "opened", 0, 0, "", groupedPipeline(99, "main", "refs/heads/main",
                            "SUCCESS", true)) + "," + groupedMr(2, "opened", 0, 0, "", "null"), "")
                            .replaceFirst("Project/10", "Project/11"));
                    case "malformed" -> new Reply("<html>Sign in</html>");
                    default -> new Reply(Integer.parseInt(failure), Map.of(), "Unavailable");
                }, Map.of(1L, pipeline(10, 31, "main", SHA), 2L, "null"));
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate());

        assertThat(paths(fixture)).filteredOn(path -> path.endsWith("/graphql")).hasSize(1);
        assertThat(fixture.requests).hasSize(3 + 2 * 3);
        assertThat(snapshot.changeRequests().getFirst().headPipeline().key()).isEqualTo(new PipelineKey("10", "31"));
        assertThat(snapshot.changeRequests().getFirst().taskSignals().unresolvedDiscussionCount()).isEqualTo(1);
        assertThat(snapshot.changeRequests().getLast().headPipeline()).isNull();
    }

    @Test
    void neverReplacesARateLimitedGroupedReadByMoreRequests() {
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + "]",
                new ArrayList<>(), body -> new Reply(429, Map.of(), "Busy"), Map.of());
        assertCode(() -> adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()), "gitlab_rate_limited");
        assertThat(fixture.requests).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unexpected iid", "duplicate iid", "pipeline id", "pipeline path", "user id", "branch ref", "branch sha",
            "branch order", "branch page"})
    void readsWithRestWhenAGroupedReadIsInconsistent(String defect) {
        String first = groupedMr(1, "opened", 0, 0, "{\"id\":\"gid://gitlab/User/12\"}", groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true));
        String second = groupedMr(2, "opened", 0, 0, "", groupedPipeline(22, "main", "refs/heads/main", "SUCCESS", true));
        String tag = groupedPipeline(58, "main", "refs/tags/main", "SUCCESS", false);
        String row = groupedPipeline(57, "main", "refs/heads/main", "SUCCESS", false);
        String changes = switch (defect) {
            case "unexpected iid" -> first + "," + second.replace("\"iid\":\"2\"", "\"iid\":\"3\"");
            case "duplicate iid" -> first + "," + second.replace("\"iid\":\"2\"", "\"iid\":\"1\"");
            case "pipeline id" -> first + "," + second.replace("Pipeline/22", "Pipeline/9999999999999999999");
            case "pipeline path" -> first + "," + second.replace("\"path\":\"/git", "\"path\":\"//elsewhere.example/git");
            case "user id" -> first.replace("User/12", "Group/12") + "," + second;
            default -> first + "," + second;
        };
        String branch = switch (defect) {
            case "branch ref" -> row.replace("\"ref\":\"main\"", "\"ref\":\"other\"");
            case "branch sha" -> row.replace(SHA, OTHER_SHA);
            case "branch order" -> tag.replace("Pipeline/58", "Pipeline/56") + "," + row;
            case "branch page" -> String.join(",", java.util.Collections.nCopies(6, tag));
            default -> row;
        };
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + "]",
                new ArrayList<>(), body -> new Reply(grouped(changes, groupedBranch(0, false, branch))),
                Map.of(1L, pipeline(10, 31, "main", SHA), 2L, pipeline(10, 32, "main", SHA)));
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(), List.of(new Branch("refs/heads/main", SHA)), Map.of()), new Gate());

        assertThat(snapshot.changeRequests()).extracting(change -> change.headPipeline().key().id()).containsExactly("31", "32");
        assertThat(snapshot.branchPipelines()).extracting(value -> value.pipeline().key().id()).containsExactly("55");
        assertThat(fixture.requests).hasSize(3 + 2 * 3 + 2);
    }

    @Test
    void keepsTheGroupsThatSucceededBeforeAFailure() {
        String rows = IntStream.rangeClosed(1, 51).mapToObj(iid -> listed(iid, "opened", "mergeable")).collect(Collectors.joining(","));
        var graphql = new ArrayList<JsonNode>();
        var fixture = groupedFixture("[" + rows + "]", graphql, body -> graphql.size() > 1 ? new Reply(403, Map.of(), "Denied")
                : new Reply(grouped(IntStream.rangeClosed(1, 50).mapToObj(iid -> groupedMr(iid, "opened", 0, 0, "",
                        groupedPipeline(7, "main", "refs/heads/main", "SUCCESS", true))).collect(Collectors.joining(",")), "")),
                Map.of(51L, pipeline(10, 31, "main", SHA)));
        var changes = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()).changeRequests();
        assertThat(changes).hasSize(51);
        assertThat(changes.subList(0, 50)).allSatisfy(change -> assertThat(change.headPipeline().key().id()).isEqualTo("7"));
        assertThat(changes.getLast().headPipeline().key().id()).isEqualTo("31");
        assertThat(fixture.requests).hasSize(4 + 3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "state", "updatedAt", "diffHeadSha", "resolvedDiscussionsCount", "approvedBy", "more approvals",
            "unsettled status", "unknown status", "no status"})
    void readsWithRestTheMergeRequestThatTheGroupedReadDoesNotFullyDescribe(String difference) {
        String complete = groupedMr(2, "opened", 0, 0, "", groupedPipeline(22, "main", "refs/heads/main", "SUCCESS", true));
        String changed = switch (difference) {
            case "missing" -> "";
            case "state" -> complete.replace("\"state\":\"opened\"", "\"state\":\"merged\"");
            case "updatedAt" -> complete.replace("06:30:15Z", "06:30:16Z");
            case "diffHeadSha" -> complete.replace("\"diffHeadSha\":\"" + SHA, "\"diffHeadSha\":\"" + OTHER_SHA);
            case "unsettled status" -> complete.replace("\"MERGEABLE\"", "\"CHECKING\"");
            case "unknown status" -> complete.replace("\"MERGEABLE\"", "\"MERGE_TIME\"");
            case "no status" -> complete.replace("\"MERGEABLE\"", "null");
            case "resolvedDiscussionsCount" -> complete.replace("\"resolvedDiscussionsCount\":0", "\"resolvedDiscussionsCount\":null");
            case "approvedBy" -> complete.replaceFirst("\"approvedBy\":\\{.*?\\}\\}", "\"approvedBy\":null");
            default -> complete.replaceFirst("\"hasNextPage\":false", "\"hasNextPage\":true");
        };
        assertThat(changed).isNotEqualTo(complete);
        String first = groupedMr(1, "opened", 0, 0, "", groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true));
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + "]",
                new ArrayList<>(), body -> new Reply(grouped(changed.isEmpty() ? first : first + "," + changed, "")),
                Map.of(2L, pipeline(10, 32, "main", OTHER_SHA)));
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate());

        assertThat(paths(fixture)).endsWith(API + "/projects/10/merge_requests/2",
                API + "/projects/10/merge_requests/2/discussions", API + "/projects/10/merge_requests/2/approvals").hasSize(6);
        assertThat(snapshot.changeRequests()).extracting(change -> change.headPipeline().key().id()).containsExactly("21", "32");
    }

    @Test
    void keepsRestForForksAndAnonymousReads() {
        String rows = "[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + "]";
        Function<JsonNode, Reply> unexpected = body -> { throw new AssertionError("Unexpected grouped read"); };
        var forks = groupedFixture(rows.replace("\"source_project_id\":10", "\"source_project_id\":25"), new ArrayList<>(), unexpected,
                Map.of(1L, "null", 2L, "null"));
        adapter(forks).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate());
        assertThat(forks.requests).hasSize(2 + 2 * 3);

        var anonymous = groupedFixture(rows, new ArrayList<>(), unexpected, Map.of(1L, "null", 2L, "null"));
        adapter(anonymous, 20, Map.of()).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate());
        assertThat(anonymous.requests).hasSize(2 + 2 * 3);
    }

    @Test
    void readsTheLastPipelineOfAnOlderCommitWithRest() {
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + ","
                        + listed(3, "opened", "mergeable") + "]", new ArrayList<>(), body -> new Reply(grouped(
                        groupedMr(1, "opened", 0, 0, "", groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true)) + ","
                                + groupedMr(2, "opened", 3, 1, "{\"id\":\"gid://gitlab/User/12\"}", "null") + ","
                                + groupedMr(3, "opened", 0, 0, "", "null"), "")),
                Map.of(2L, pipeline(10, 42, "main", OTHER_SHA), 3L, "null"));
        var changes = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()).changeRequests();
        assertThat(changes).extracting(change -> change.headPipeline() == null ? null : change.headPipeline().key().id())
                .containsExactly("21", "42", null);
        assertThat(changes.get(1).taskSignals()).satisfies(signals -> {
            assertThat(signals.unresolvedDiscussionCount()).isEqualTo(2);
            assertThat(signals.approvedProviderIds()).containsExactly("12");
            assertThat(signals.mergeStatus()).isEqualTo("mergeable");
        });
        assertThat(paths(fixture)).endsWith(API + "/projects/10/merge_requests/2", API + "/projects/10/merge_requests/3").hasSize(5);
    }

    @Test
    void confirmsAConflictWithTheMergeRequestItself() {
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "conflict") + "]",
                new ArrayList<>(), body -> new Reply(grouped(
                        groupedMr(1, "opened", 0, 0, "", groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true)) + ","
                                + groupedMr(2, "opened", 3, 1, "{\"id\":\"gid://gitlab/User/12\"}",
                                groupedPipeline(22, "main", "refs/heads/main", "SUCCESS", true))
                                .replace("CAN_BE_MERGED", "CANNOT_BE_MERGED_RECHECK").replace("MERGEABLE", "CONFLICT"), "")),
                Map.of(2L, pipeline(10, 22, "main", SHA)));
        var change = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()).changeRequests().getLast();
        assertThat(change.taskSignals().mergeStatus()).isEqualTo("mergeable");
        assertThat(change.taskSignals().conflictState()).isEqualTo(ConflictState.CLEAR);
        assertThat(change.taskSignals().unresolvedDiscussionCount()).isEqualTo(2);
        assertThat(change.taskSignals().approvedProviderIds()).containsExactly("12");
        assertThat(paths(fixture)).endsWith(API + "/projects/10/merge_requests/2").hasSize(4);
    }

    @Test
    void reportsTheConflictThatAMissingApprovalHides() {
        String pipeline = groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true);
        var checks = List.of("CAN_BE_MERGED", "CANNOT_BE_MERGED", "CANNOT_BE_MERGED_RECHECK", "CHECKING", "CAN_BE_MERGED");
        var fixture = groupedFixture("[" + IntStream.rangeClosed(1, 5).mapToObj(iid -> listed(iid, "opened", "not_approved"))
                .collect(Collectors.joining(",")) + "]", new ArrayList<>(), body -> new Reply(grouped(
                IntStream.rangeClosed(1, 5).mapToObj(iid -> groupedMr(iid, "opened", 0, 0, "", iid == 5 ? "null" : pipeline)
                        .replace("MERGEABLE", "NOT_APPROVED").replace("CAN_BE_MERGED", checks.get(iid - 1)))
                        .collect(Collectors.joining(",")), "")), Map.of(3L, "checking", 4L, "checking", 5L, "checking"));
        var changes = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()).changeRequests();
        assertThat(changes).extracting(change -> change.taskSignals().conflictState()).containsExactly(
                ConflictState.CLEAR, ConflictState.CONFLICT, ConflictState.CONFLICT, ConflictState.UNKNOWN, ConflictState.UNKNOWN);
        assertThat(changes.subList(0, 3)).allSatisfy(change ->
                assertThat(change.taskSignals().mergeStatus()).isEqualTo("not_approved"));
        // GitLab already checked the first two, whose pipeline is known: only the others need their detail.
        assertThat(paths(fixture)).endsWith(API + "/projects/10/merge_requests/3", API + "/projects/10/merge_requests/4",
                API + "/projects/10/merge_requests/5").hasSize(6);
    }

    @Test
    void keepsAKnownConflictWhileGitLabChecksAForkAgain() {
        String rows = "[" + IntStream.rangeClosed(1, 4).mapToObj(iid -> listed(iid, "opened", "not_approved"))
                .collect(Collectors.joining(",")) + "]";
        // Without grouped reads, only the list still tells what the last completed check found.
        var fixture = groupedFixture(rows.replace("\"source_project_id\":10", "\"source_project_id\":25")
                        .replace("can_be_merged", "cannot_be_merged_recheck"), new ArrayList<>(),
                body -> { throw new AssertionError("Unexpected grouped read"); },
                Map.of(1L, "checking", 2L, "null", 3L, "pushed checking", 4L, "empty checking"));
        var changes = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()).changeRequests();
        assertThat(changes).extracting(change -> change.taskSignals().conflictState()).containsExactly(
                ConflictState.CONFLICT, ConflictState.CLEAR, ConflictState.UNKNOWN, ConflictState.UNKNOWN);
        assertThat(changes).extracting(change -> change.taskSignals().mergeStatus())
                .containsExactly("not_approved", "mergeable", "checking", "checking");
        assertThat(changes).allSatisfy(change -> assertThat(change.taskSignals().unresolvedDiscussionCount()).isEqualTo(1));
    }

    @Test
    void doesNotCallAMergeRequestWithoutCommitsAConflict() {
        String pipeline = groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true);
        var fixture = groupedFixture("[" + listed(1, "opened", "draft_status") + "," + listed(2, "opened", "draft_status") + "]",
                new ArrayList<>(), body -> new Reply(grouped(IntStream.rangeClosed(1, 2).mapToObj(iid ->
                        groupedMr(iid, "opened", 0, 0, "", iid == 1 ? pipeline : "null").replace("MERGEABLE", "DRAFT_STATUS")
                                .replace("CAN_BE_MERGED", "CANNOT_BE_MERGED").replace("\"commitCount\":3", "\"commitCount\":0"))
                        .collect(Collectors.joining(",")), "")), Map.of(2L, "empty"));
        var changes = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()).changeRequests();
        assertThat(changes).extracting(change -> change.taskSignals().conflictState())
                .containsExactly(ConflictState.UNKNOWN, ConflictState.UNKNOWN);
        assertThat(paths(fixture)).endsWith(API + "/projects/10/merge_requests/2").hasSize(4);
    }

    @Test
    void doesNotReadAMergedRequestForItsConflictCheck() {
        var fixture = new GitLabTestFixture(request -> {
            String path = request.uri().getRawPath();
            if (path.equals(API + "/metadata")) return new Reply(METADATA_17);
            if (path.equals(PROJECT + "/merge_requests")) return new Reply("[" + listed(3, "opened", "mergeable") + "]");
            if (path.endsWith("/commits/" + SHA + "/merge_requests")) {
                return new Reply("[" + listed(1, "merged", "not_open") + "," + listed(2, "merged", "not_open") + "]");
            }
            assertThat(path).isEqualTo("/git/api/graphql");
            String pipeline = groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true);
            return new Reply(grouped((groupedMr(1, "merged", 0, 0, "", pipeline) + "," + groupedMr(2, "merged", 0, 0, "", pipeline))
                    .replace("MERGEABLE", "NOT_OPEN").replace("CAN_BE_MERGED", "UNCHECKED") + ","
                    + groupedMr(3, "opened", 0, 0, "", pipeline), ""));
        });
        var changes = adapter(fixture).read(input(BASE, true, List.of(SHA), List.of(), Map.of()), new Gate()).changeRequests();
        assertThat(changes).hasSize(3).allSatisfy(change -> assertThat(change.headPipeline().key().id()).isEqualTo("21"));
        assertThat(changes).filteredOn(change -> change.taskSignals() == null).hasSize(2);
        assertThat(fixture.requests).hasSize(4);
    }

    @Test
    void asksTheMergeRequestItselfWhenGroupedReadsOmitTheConflictCheck() {
        String pipeline = groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true);
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + "]",
                new ArrayList<>(), body -> new Reply(grouped(groupedMr(1, "opened", 0, 0, "", pipeline) + ","
                        + groupedMr(2, "opened", 0, 0, "", pipeline).replace("\"CAN_BE_MERGED\"", "null"), "")),
                Map.of(2L, pipeline(10, 22, "main", SHA)));
        var change = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()).changeRequests().getLast();
        assertThat(change.taskSignals().conflictState()).isEqualTo(ConflictState.CLEAR);
        assertThat(paths(fixture)).endsWith(API + "/projects/10/merge_requests/2").hasSize(4);
    }

    @Test
    void readsAllSignalsAgainWhenTheMergeRequestChangesBeforeItsDetailIsRead() {
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + "]",
                new ArrayList<>(), body -> new Reply(grouped(
                        groupedMr(1, "opened", 0, 0, "", groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true)) + ","
                                + groupedMr(2, "opened", 0, 0, "{\"id\":\"gid://gitlab/User/12\"}", "null"), "")),
                Map.of(2L, "pushed"));
        var change = adapter(fixture).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()).changeRequests().getLast();
        assertThat(change.sha()).isEqualTo(OTHER_SHA);
        assertThat(change.taskSignals().approvedProviderIds()).isEmpty();
        assertThat(change.taskSignals().unresolvedDiscussionCount()).isEqualTo(1);
        assertThat(fixture.requests).hasSize(3 + 3);
    }

    @Test
    void neverReportsAMissingPermissionAsAMissingPipeline() {
        var denied = groupedFixture("[" + listed(1, "opened", "mergeable") + "," + listed(2, "opened", "mergeable") + "]",
                new ArrayList<>(), body -> new Reply(grouped(groupedMr(1, "opened", 0, 0, "", "null") + ","
                        + groupedMr(2, "opened", 0, 0, "", "null"), "")), Map.of(1L, "denied"));
        assertCode(() -> adapter(denied).read(input(BASE, true, List.of(), List.of(), Map.of()), new Gate()), "gitlab_invalid_response");

        // The list already holds the head pipeline: only the branches need a grouped read.
        String complete = listed(1, "opened", "mergeable");
        complete = "[" + complete.substring(0, complete.lastIndexOf('}')) + ",\"head_pipeline\":null}]";
        var branches = List.of(new Branch("refs/heads/main", SHA), new Branch("refs/heads/old", SHA), new Branch("refs/heads/new", SHA));
        String empty = grouped(null, groupedBranch(0, false) + groupedBranch(1, false) + groupedBranch(2, false));
        var contradicted = groupedFixture(complete, new ArrayList<>(), body -> new Reply(empty), Map.of());
        assertCode(() -> adapter(contradicted).read(input(BASE, true, List.of(), branches, Map.of()), new Gate()), "gitlab_invalid_response");

        var confirmed = groupedFixture(complete, new ArrayList<>(), body -> new Reply(empty), Map.of());
        var absent = List.of(new Branch("refs/heads/absent", SHA), new Branch("refs/heads/old", SHA), new Branch("refs/heads/new", SHA));
        var snapshot = adapter(confirmed).read(input(BASE, true, List.of(), absent, Map.of()), new Gate());
        assertThat(snapshot.branchPipelines()).hasSize(3).allSatisfy(branch -> assertThat(branch.pipeline()).isNull());
        assertThat(paths(confirmed)).filteredOn(path -> path.endsWith("/pipelines")).hasSize(1);
    }

    @Test
    void readsWithRestTheBranchWhosePipelineIsBeyondTheGroupedPage() {
        String tags = IntStream.iterate(65, id -> id - 1).limit(5)
                .mapToObj(id -> groupedPipeline(id, "main", "refs/tags/main", "SUCCESS", false)).collect(Collectors.joining(","));
        String change = groupedMr(1, "opened", 0, 0, "", groupedPipeline(21, "main", "refs/heads/main", "SUCCESS", true));
        var fixture = groupedFixture("[" + listed(1, "opened", "mergeable") + "]", new ArrayList<>(), body -> new Reply(grouped(change, groupedBranch(0, true, tags)
                + groupedBranch(1, false, groupedPipeline(70, "old", "refs/heads/old", "SUCCESS", false).replace(SHA, OTHER_SHA)))), Map.of());
        var snapshot = adapter(fixture).read(input(BASE, true, List.of(), List.of(new Branch("refs/heads/main", SHA),
                new Branch("refs/heads/old", OTHER_SHA)), Map.of()), new Gate());
        assertThat(snapshot.branchPipelines()).extracting(branch -> branch.pipeline().key().id()).containsExactly("55", "70");
        assertThat(paths(fixture)).endsWith(PROJECT + "/pipelines", PROJECT + "/pipelines/55").hasSize(5);
    }

    private static GitLabTestFixture groupedFixture(String openList, List<JsonNode> graphql, Function<JsonNode, Reply> answer,
                                                    Map<Long, String> restPipelines) {
        return new GitLabTestFixture(request -> {
            String path = request.uri().getRawPath();
            if (path.equals(API + "/metadata")) return new Reply(METADATA_17);
            if (path.equals(PROJECT + "/merge_requests")) return new Reply(openList);
            if (path.equals("/git/api/graphql")) {
                var body = JSON.readTree(requestBody(request));
                graphql.add(body);
                return answer.apply(body);
            }
            if (path.equals(PROJECT + "/pipelines") && request.uri().getRawQuery().contains("ref=absent")) return new Reply("[]");
            if (path.equals(PROJECT + "/pipelines")) return new Reply("[" + pipeline(10, 55, "main", SHA) + "]");
            if (path.equals(PROJECT + "/pipelines/55")) return new Reply(pipelineDetail(10, 55, "main", SHA, false));
            var matcher = Pattern.compile(API + "/projects/10/merge_requests/([0-9]+)(/[a-z]+)?").matcher(path);
            if (matcher.matches() && "/discussions".equals(matcher.group(2))) return new Reply("""
                    [{"id":"open","individual_note":false,"notes":[{"system":false,"resolvable":true,"resolved":false}]}]
                    """);
            if (matcher.matches() && "/approvals".equals(matcher.group(2))) return new Reply("{\"approved_by\":[]}");
            if (matcher.matches() && restPipelines.containsKey(Long.valueOf(matcher.group(1)))) {
                String head = restPipelines.get(Long.valueOf(matcher.group(1)));
                String detail = listed(Integer.parseInt(matcher.group(1)), "opened", "mergeable");
                if (head.contains("checking")) detail = detail.replace("can_be_merged", "checking").replace("mergeable", "checking");
                if (head.startsWith("pushed")) detail = detail.replace(SHA, OTHER_SHA);
                if (head.startsWith("empty")) {
                    detail = detail.replace("can_be_merged", "cannot_be_merged").replace("mergeable", "draft_status");
                    detail = detail.substring(0, detail.lastIndexOf('}'))
                            + ",\"diff_refs\":{\"base_sha\":\"" + SHA + "\",\"head_sha\":\"" + SHA + "\",\"start_sha\":\"" + SHA + "\"}}";
                }
                if (Pattern.matches("(empty|pushed)?\\s*(checking)?", head)) head = "null";
                return new Reply(head.equals("denied") ? detail
                        : detail.substring(0, detail.lastIndexOf('}')) + ",\"head_pipeline\":" + head + "}");
            }
            throw new AssertionError("Unexpected request: " + request.uri());
        });
    }

    private static List<String> paths(GitLabTestFixture fixture) {
        return fixture.requests.stream().map(request -> request.uri().getRawPath()).toList();
    }

    private static byte[] requestBody(HttpRequest request) {
        var subscriber = HttpResponse.BodySubscribers.ofByteArray();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscriber.onSubscribe(subscription); }
            @Override public void onNext(ByteBuffer item) { subscriber.onNext(List.of(item)); }
            @Override public void onError(Throwable error) { subscriber.onError(error); }
            @Override public void onComplete() { subscriber.onComplete(); }
        });
        return subscriber.getBody().toCompletableFuture().join();
    }

    private static String listed(int iid, String state, String mergeStatus) {
        return mr(10, iid, state, "Listed " + iid, """
                ,"source_project_id":10,"target_project_id":10,"sha":"%s","updated_at":"2026-11-07T06:30:15.123Z",
                "merge_status":"can_be_merged","detailed_merge_status":"%s"
                """.formatted(SHA, mergeStatus));
    }

    private static String grouped(String mergeRequests, String branches) {
        return """
                {"data":{"projects":{"nodes":[{"id":"gid://gitlab/Project/10","webUrl":"%s/git/team/service"%s%s}]}}}
                """.formatted(HOST, mergeRequests == null ? "" : ",\"mergeRequests\":{\"nodes\":[" + mergeRequests + "]}", branches);
    }

    private static String groupedMr(int iid, String state, int resolvable, int resolved, String approvedBy, String pipeline) {
        return """
                {"iid":"%d","state":"%s","updatedAt":"2026-11-07T06:30:15Z","diffHeadSha":"%s","mergeStatusEnum":"CAN_BE_MERGED","commitCount":3,"detailedMergeStatus":"MERGEABLE","resolvableDiscussionsCount":%d,\
                "resolvedDiscussionsCount":%d,"approvedBy":{"nodes":[%s],"pageInfo":{"hasNextPage":false}},"headPipeline":%s}"""
                .formatted(iid, state, SHA, resolvable, resolved, approvedBy, pipeline);
    }

    private static String groupedBranch(int index, boolean more, String... pipelines) {
        return ",\"b%d\":{\"nodes\":[%s],\"pageInfo\":{\"hasNextPage\":%s}}".formatted(index, String.join(",", pipelines), more);
    }

    private static String groupedPipeline(long id, String ref, String refPath, String status, boolean project) {
        return """
                {"id":"gid://gitlab/Ci::Pipeline/%d","status":"%s","ref":"%s","refPath":"%s","sha":"%s","source":"push",
                "path":"/git/team/service/-/pipelines/%d","createdAt":"2026-11-07T07:00:00Z","updatedAt":"2026-11-07T07:05:00Z"%s}
                """.formatted(id, status, ref, refPath, SHA, id, project ? ",\"project\":{\"id\":\"gid://gitlab/Project/10\"}" : "");
    }

    private static GitLabTestFixture metadataFixture(Reply metadata) {
        return new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata", API + "/version" -> metadata;
            case PROJECT + "/merge_requests" -> new Reply("[]");
            default -> throw new AssertionError("Unexpected request");
        });
    }

    private static GitLabTestFixture licenseFixture(String metadata) {
        return new GitLabTestFixture(request -> switch (request.uri().getRawPath()) {
            case API + "/metadata" -> new Reply(metadata);
            case PROJECT + "/merge_requests" ->
                    new Reply("[" + mr(10, 3, "opened", "Observed MR", ",\"head_pipeline\":null") + "]");
            case API + "/projects/10/merge_requests/3/discussions" -> new Reply("[]");
            case API + "/projects/10/merge_requests/3/approvals" -> new Reply("{\"approved_by\":[]}");
            default -> throw new AssertionError("Unexpected request");
        });
    }

    private static FixtureAdapter adapter(GitLabTestFixture fixture) {
        return adapter(fixture, 20);
    }

    private static FixtureAdapter adapter(GitLabTestFixture fixture, int maxPages) {
        return adapter(fixture, maxPages, Map.of("example", new Instance(TOKEN, Hosting.SELF_MANAGED)));
    }

    private static FixtureAdapter adapter(GitLabTestFixture fixture, int maxPages, Map<String, Instance> instances) {
        var limits = new ForgeProperties(Duration.ofSeconds(120), Duration.ofSeconds(10),
                300, maxPages, 2_097_152, 16_777_216, 500, 200, 5000, 10000, 4,
                Duration.ofMinutes(5), Duration.ofMinutes(15), 50);
        var adapter = new GitLabAdapter(limits, new GitLabTransport(fixture.client, limits.maxResponseBytes()), JSON,
                Clock.fixed(NOW, ZoneOffset.UTC));
        var configured = instances.getOrDefault("example", new Instance(null, Hosting.UNKNOWN));
        var access = new Access(configured.token(), ForgeConnectionSettings.Hosting.valueOf(configured.hosting().name()));
        return (input, gate) -> adapter.read(input, gate, access);
    }

    private interface FixtureAdapter {
        Snapshot read(RefreshInput input, ForgeRequestGate gate);
    }

    private static RefreshInput input(URI base, boolean enabled, List<String> commits, List<Branch> branches,
                                      Map<String, CachedAssociations> cache) {
        return new RefreshInput(new Source(REPOSITORY_ID, FORGE_ID, "example", ForgeProvider.GITLAB,
                base, 1, "team/service"), new Settings(REPOSITORY_ID, 1, enabled, 30, 100),
                new Selection(UUID.randomUUID(), NOW, null, NOW, NOW.minus(Duration.ofDays(30)), commits, branches),
                cache);
    }

    private static Reply next(String body, String href) {
        return new Reply(200, Map.of("Link", List.of("<" + href + ">; rel=\"next\", <?page=1>; rel=\"first\"")), body);
    }

    private static String mr(long project, long iid, String state, String title, String additionalFields) {
        return """
                {"project_id":%d,"iid":%d,"id":%d,"state":"%s","title":"%s"%s}
                """.formatted(project, iid, project * 100 + iid, state, title, additionalFields);
    }

    private static String pipeline(long project, long id, String ref, String sha) {
        return """
                {"project_id":%d,"id":%d,"ref":"%s","sha":"%s","status":"provider_future_status"}
                """.formatted(project, id, ref, sha);
    }

    private static String pipelineDetail(long project, long id, String ref, String sha, boolean tag) {
        return """
                {"project_id":%d,"id":%d,"ref":"%s","sha":"%s","status":"provider_future_status","tag":%s}
                """.formatted(project, id, ref, sha, tag);
    }

    static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ForgeException.class,
                error -> assertThat(error.getCode()).isEqualTo(code));
    }
}
