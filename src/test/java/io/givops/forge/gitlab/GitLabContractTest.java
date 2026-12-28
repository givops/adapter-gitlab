package io.givops.forge.gitlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.givops.adapters.ContextSigner;
import io.givops.adapters.CredentialHost;
import io.givops.forge.config.ForgeProperties;
import io.givops.forge.model.ChangeRequestLifecycle;
import io.givops.forge.model.ForgeModels.ConflictState;
import io.givops.forge.model.ForgeModels.CiState;
import io.givops.forge.port.ForgeAdapter;
import io.givops.forge.port.ForgeProviderDefinition;
import io.givops.ticketing.config.TicketProperties;
import io.givops.ticketing.port.TicketProviderAdapter;
import io.givops.ticketing.port.TicketProviderDefinition;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

class GitLabContractTest {
    private final GitLabTicketDefinition definition = GitLabTicketsTest.DEFINITION;
    @Test void scopesLocalQualifiedAndUrlReferencesWithoutCollisions() {
        assertThat(definition.normalizeIssueKey("#7", "team/payments")).contains("team/payments#7");
        assertThat(definition.normalizeIssueKey("other/payments#7", "team/payments")).isEmpty();
        assertThat(definition.normalizeIssueKey("team/payments#7", "team/payments")).contains("team/payments#7");
        assertThat(definition.normalizeIssueKey("#0", "team/payments")).isEmpty();
        var result = definition.issueReference(URI.create("https://gitlab.example.test/gitlab/team/payments/-/issues/7"),
                URI.create("https://gitlab.example.test/gitlab")).orElseThrow();
        assertThat(result.issueKey()).isEqualTo("team/payments#7"); assertThat(result.contextPath()).isEqualTo("/gitlab");
        assertThat(definition.issueReference(URI.create("https://evil.example.test/team/payments/-/issues/7"), GitLabTicketsTest.BASE)).isEmpty();
        assertThat(definition.issueReference(URI.create("https://gitlab.example.test/team/payments/-/issues/7?redirect=evil"))).isEmpty();
    }
    @Test void recognizesNativeWorkItemUrlsWithinThePinnedInstanceContext() {
        URI base = URI.create("https://gitlab.example.test/gitlab");
        var reference = definition.issueReference(URI.create(base + "/team/payments/-/work_items/7"), base).orElseThrow();
        assertThat(reference.issueKey()).isEqualTo("team/payments#7");
        assertThat(reference.contextPath()).isEqualTo("/gitlab");
        for (String candidate : java.util.List.of(
                "https://evil.example.test/gitlab/team/payments/-/work_items/7",
                "https://gitlab.example.test/other/team/payments/-/work_items/7",
                "https://gitlab.example.test/gitlab/team/payments/-/work_items/7?redirect=other",
                "https://gitlab.example.test/gitlab/team/payments/-/work_items/7#fragment",
                "https://secret@gitlab.example.test/gitlab/team/payments/-/work_items/7",
                "https://gitlab.example.test/gitlab/team/payments/-/work_items/0")) {
            assertThat(definition.issueReference(URI.create(candidate), base)).as(candidate).isEmpty();
        }
    }
    @Test void rejectsUnsafeBaseUrlsAndProjectPaths() {
        for (String value : java.util.List.of("http://gitlab.example.test", "https://token@gitlab.example.test", "https://gitlab.example.test/../other", "https://gitlab.example.test?token=secret"))
            assertThatThrownBy(() -> definition.normalizeBaseUrl(URI.create(value))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> definition.validateProject("42", "team/../secret")).isInstanceOf(RuntimeException.class);
    }
    @Test void packagesOneArtifactWithBothIndependentDomains() throws Exception {
        var metadata = new java.util.Properties();
        try (var stream = getClass().getResourceAsStream("/META-INF/givops-adapter.properties")) { metadata.load(stream); }
        assertThat(metadata.getProperty("domains")).isEqualTo("ticketing,forge");
        var forgeDefinition = new GitLabForgeDefinition(new GitLabProperties(Map.of()));
        assertThat(forgeDefinition.capabilities()).contains("forge.open-change-requests");
        assertThat(metadata.getProperty("sdkApiVersion")).isEqualTo("0.5")
                .isEqualTo(definition.sdkApiVersion()).isEqualTo(forgeDefinition.sdkApiVersion());
        assertThat(metadata.getProperty("adapterVersion")).isEqualTo("0.5.0-SNAPSHOT")
                .isEqualTo(definition.adapterVersion()).isEqualTo(forgeDefinition.adapterVersion());
        assertThat(definition.capabilities()).contains("ticketing.read", "ticketing.browse", "ticketing.content", "ticketing.navigation",
                "ticketing.project-create", "ticketing.version-create", "ticketing.issue-create").doesNotContain("ticketing.write", "ticketing.assets");
        assertThat(definition.commandLabels().get("versionResource")).isEqualTo("Milestone");
        io.givops.adapters.testkit.AdapterTestkit.verifyDefinition(definition);
        io.givops.adapters.testkit.AdapterTestkit.verifyDefinition(forgeDefinition);
        definition.validateCreateProjectKey("new-project");
        assertThatThrownBy(() -> definition.validateProjectKey("new-project")).isInstanceOf(RuntimeException.class);
    }
    @Test void registersBothDomainsWithoutHostComponentScanning() {
        runner().withBean(ForgeProperties.class, GitLabContractTest::forgeLimits)
                .withBean(TicketProperties.class, GitLabTicketsTest::limits)
                .withBean(CredentialHost.class, () -> request -> { throw new AssertionError("Registration must not capture credentials"); })
                .withBean(ContextSigner.class, () -> (provider, namespace, parts) -> "context")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ForgeAdapter.class).hasSingleBean(TicketProviderAdapter.class)
                            .hasSingleBean(io.givops.ticketing.port.TicketBrowseAdapter.class)
                            .hasSingleBean(io.givops.ticketing.port.TicketContentAdapter.class)
                            .hasSingleBean(io.givops.ticketing.port.TicketNavigationAdapter.class)
                            .doesNotHaveBean(io.givops.ticketing.port.TicketAssetAdapter.class)
                            .hasSingleBean(ForgeProviderDefinition.class).hasSingleBean(TicketProviderDefinition.class)
                            .hasSingleBean(io.givops.forge.port.ForgeGroupHierarchyAdapter.class)
                            .hasSingleBean(io.givops.forge.port.OpenChangeRequestReader.class);
                });
    }
    @Test void broadHostScanningDoesNotEvaluateOptionalDomainsBeforeHostBeans() {
        new ApplicationContextRunner().withUserConfiguration(ScanningHost.class)
                .withConfiguration(AutoConfigurations.of(GitLabConfiguration.class))
                .run(context -> assertThat(context).hasNotFailed()
                        .hasSingleBean(ForgeAdapter.class).hasSingleBean(TicketProviderAdapter.class)
                        .hasSingleBean(io.givops.forge.command.PipelineCommandProvider.class));
    }
    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.context.annotation.ComponentScan(basePackageClasses = GitLabConfiguration.class,
            excludeFilters = @org.springframework.context.annotation.ComponentScan.Filter(
                    type = org.springframework.context.annotation.FilterType.ANNOTATION,
                    classes = org.springframework.boot.autoconfigure.AutoConfiguration.class))
    static class ScanningHost {
        @org.springframework.context.annotation.Bean ForgeProperties hostForgeProperties() { return forgeLimits(); }
        @org.springframework.context.annotation.Bean TicketProperties hostTicketProperties() { return GitLabTicketsTest.limits(); }
        @org.springframework.context.annotation.Bean JsonMapper hostMapper() { return JsonMapper.builder().build(); }
        @org.springframework.context.annotation.Bean Clock hostClock() { return Clock.systemUTC(); }
        @org.springframework.context.annotation.Bean CredentialHost hostCredentials() {
            return request -> { throw new AssertionError("Registration must not capture credentials"); };
        }
        @org.springframework.context.annotation.Bean ContextSigner hostSigner() { return (provider, namespace, parts) -> "context"; }
    }
    @Test void forgeDomainRunsWithoutTicketHost() {
        runner().withBean(ForgeProperties.class, GitLabContractTest::forgeLimits).run(context ->
                assertThat(context).hasNotFailed().hasSingleBean(ForgeAdapter.class).doesNotHaveBean(TicketProviderAdapter.class));
    }
    @Test void ticketDomainRunsWithoutForgeHost() {
        runner().withBean(TicketProperties.class, GitLabTicketsTest::limits)
                .withBean(CredentialHost.class, () -> request -> { throw new AssertionError(); })
                .withBean(ContextSigner.class, () -> (provider, namespace, parts) -> "context")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(TicketProviderAdapter.class).doesNotHaveBean(ForgeAdapter.class));
    }
    @Test void normalizesLifecycleAndTaskSignalsInsideTheProvider() {
        assertThat(GitLabPayload.lifecycle("opened")).isEqualTo(ChangeRequestLifecycle.OPEN);
        assertThat(GitLabPayload.lifecycle("merged")).isEqualTo(ChangeRequestLifecycle.MERGED);
        assertThat(GitLabPayload.lifecycle("closed")).isEqualTo(ChangeRequestLifecycle.CLOSED);
        assertThat(GitLabPayload.lifecycle("future-state")).isEqualTo(ChangeRequestLifecycle.UNKNOWN);
        var signals = GitLabPayload.signals(2, java.util.Set.of("1"), true, "conflict", ConflictState.CONFLICT, null);
        assertThat(signals.conflictState()).isEqualTo(ConflictState.CONFLICT);
        assertThat(signals.ciSummary().state()).isEqualTo(CiState.UNKNOWN);
    }
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "cannot_be_merged,         not_approved,         CONFLICT",
            "cannot_be_merged,         draft_status,         CONFLICT",
            "cannot_be_merged,         conflict,             CONFLICT",
            "cannot_be_merged,         cannot_be_merged,     CONFLICT",
            "cannot_be_merged_recheck, not_approved,         CONFLICT",
            "can_be_merged,            not_approved,         CLEAR",
            "can_be_merged,            need_rebase,          CLEAR",
            "can_be_merged,            mergeable,            CLEAR",
            "can_be_merged,            can_be_merged,        CLEAR",
            "can_be_merged,            conflict,             UNKNOWN",
            "cannot_be_merged,         commits_status,       UNKNOWN",
            "unchecked,                unchecked,            UNKNOWN",
            "unchecked,                not_approved,         UNKNOWN",
            "checking,                 checking,             UNKNOWN",
            "future_status,            mergeable,            UNKNOWN",
            "-,                        mergeable,            UNKNOWN",
            "-,                        -,                    UNKNOWN"})
    void findsAConflictBehindAnyOtherObstacle(String conflictCheck, String detailedStatus, ConflictState expected) {
        assertThat(GitLabPayload.conflict(conflictCheck, detailedStatus)).isEqualTo(expected);
    }
    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(GitLabConfiguration.class))
                .withBean(JsonMapper.class, () -> JsonMapper.builder().build()).withBean(Clock.class, Clock::systemUTC);
    }
    static ForgeProperties forgeLimits() {
        return new ForgeProperties(Duration.ofSeconds(30), Duration.ofSeconds(2), 100, 10, 262_144, 1_048_576,
                50, 50, 500, 1000, 4, Duration.ofMinutes(5), Duration.ofMinutes(15), 50);
    }
}
